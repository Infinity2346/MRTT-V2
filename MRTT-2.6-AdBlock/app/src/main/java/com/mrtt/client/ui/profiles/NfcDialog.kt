package com.mrtt.client.ui

import android.content.Context
import android.content.Intent
import android.provider.Settings
import android.widget.Toast
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.material3.Button
import androidx.compose.material3.FilterChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import com.mrtt.client.AppActivity
import com.mrtt.client.NfcShare
import com.mrtt.client.Type4Tag

/** Включён ли NFC и сколько раз окно возвращалось на экран: после этого чтение заводят заново. */
@Composable
private fun rememberNfcState(): Pair<Boolean, Int> {
    val context = LocalContext.current
    val adapter = remember(context) { NfcShare.adapter(context) }
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    var enabled by remember { mutableStateOf(adapter?.isEnabled == true) }
    var resumed by remember { mutableIntStateOf(0) }
    DisposableEffect(lifecycle) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) { enabled = adapter?.isEnabled == true; resumed++ }
        }
        lifecycle.addObserver(observer)
        onDispose { lifecycle.removeObserver(observer) }
    }
    return enabled to resumed
}

private fun openNfcSettings(context: Context) {
    runCatching { context.startActivity(Intent(Settings.ACTION_NFC_SETTINGS)) }
        .onFailure { Toast.makeText(context, "Откройте настройки NFC вручную", Toast.LENGTH_SHORT).show() }
}

/** Получить конфиг с метки или телефона рядом. Пока окно закрыто, приложение ничего не читает. */
@Composable
internal fun NfcReceiveDialog(onLink: (String) -> Unit, onClose: () -> Unit) {
    val context = LocalContext.current
    val activity = AppActivity.currentActivity
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    val (enabled, resumed) = rememberNfcState()
    val deliver by rememberUpdatedState(onLink)
    var problem by remember { mutableStateOf("") }
    DisposableEffect(activity, enabled, resumed) {
        if (activity != null && enabled && lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)) runCatching {
            NfcShare.listen(activity) { tag ->
                val result = NfcShare.read(tag)
                activity.runOnUiThread { result.fold({ deliver(it) }, { problem = it.message ?: "Не получилось. Приложите ещё раз." }) }
            }
        }
        onDispose { if (activity != null) NfcShare.stopListening(activity) }
    }
    MrttDialog(onDismissRequest = onClose, title = { Text("Получить по NFC", fontWeight = FontWeight.Bold) }, text = {
        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
            if (!enabled) Text("NFC выключен. Включите его в настройках телефона.")
            else {
                Text("Приложите телефон спинкой к метке или к другому телефону и подержите.")
                Text("На другом телефоне откройте в MRTT отправку профиля, «Передать через NFC» и «На телефон рядом».",
                    style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                if (problem.isNotEmpty()) Text(problem, color = MaterialTheme.colorScheme.error)
            }
        }
    }, confirmButton = {
        if (!enabled) Button(onClick = { openNfcSettings(context) }) { Text("Включить NFC") }
        else OutlinedButton(onClick = onClose) { Text("Отмена") }
    }, dismissButton = { if (!enabled) OutlinedButton(onClick = onClose) { Text("Отмена") } })
}

/** Записать конфиг на метку или передать на телефон рядом. */
@Composable
internal fun NfcDialog(link: String, onClose: () -> Unit) {
    val context = LocalContext.current
    val activity = AppActivity.currentActivity
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    val (enabled, resumed) = rememberNfcState()
    val size = remember(link) { NfcShare.message(link).toByteArray().size }
    val canPhone = remember(context) { NfcShare.canBeTag(context) && size <= Type4Tag.MAX_MESSAGE }
    val fits = NfcShare.smallestTag(size)
    var toPhone by remember { mutableStateOf(fits == null && canPhone) }
    var status by remember { mutableStateOf("") }
    var done by remember { mutableStateOf(false) }
    DisposableEffect(activity, enabled, toPhone, done, resumed) {
        if (activity != null && enabled && !done && lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)) runCatching {
            if (toPhone) NfcShare.offer(activity, link)
            else NfcShare.listen(activity) { tag ->
                val result = NfcShare.write(tag, link)
                activity.runOnUiThread {
                    status = result.fold({ "Готово: метка записана." }, { it.message ?: "Не получилось. Приложите ещё раз." })
                    done = result.isSuccess
                }
            }
        }
        onDispose {
            if (activity != null) {
                NfcShare.stopOffering(activity)
                NfcShare.stopListening(activity)
            }
        }
    }
    MrttDialog(onDismissRequest = onClose, title = { Text("Передать через NFC", fontWeight = FontWeight.Bold) }, text = {
        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
            if (canPhone) Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                FilterChip(!toPhone, { toPhone = false; done = false; status = "" }, { Text("На метку") })
                FilterChip(toPhone, { toPhone = true; done = false; status = "" }, { Text("На телефон рядом") })
            }
            when {
                !enabled -> Text("NFC выключен. Включите его в настройках телефона.")
                status.isNotEmpty() -> Text(status, color = if (done) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.error)
                toPhone -> Text("Приложите телефоны спинками друг к другу и подержите. На другом телефоне экран должен быть включён, а MRTT установлен.")
                else -> Text("Приложите метку к спинке телефона.")
            }
            if (!toPhone) {
                Text(if (fits != null) "Нужно $size байт, подойдёт $fits или больше."
                    else "Нужно $size байт. На обычные наклейки столько не влезает: нужна метка от ${(size + 1023) / 1024} КБ" +
                        if (canPhone) ", или передайте на телефон рядом." else ".",
                    style = MaterialTheme.typography.bodySmall)
                Text("Метка откроет доступ любому, кто её приложит. Лучше записать отдельный конфиг со сроком и лимитом устройств.",
                    style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        }
    }, confirmButton = {
        if (!enabled) Button(onClick = { openNfcSettings(context) }) { Text("Включить NFC") }
        else Button(onClick = onClose) { Text("Готово") }
    }, dismissButton = { if (!enabled) OutlinedButton(onClick = onClose) { Text("Отмена") } })
}
