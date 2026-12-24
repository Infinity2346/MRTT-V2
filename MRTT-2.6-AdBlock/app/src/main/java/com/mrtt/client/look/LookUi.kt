package com.mrtt.client.ui

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.net.Uri
import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectTransformGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.PowerSettingsNew
import androidx.compose.material3.Button
import androidx.compose.material3.Checkbox
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Slider
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.core.content.FileProvider
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.mrtt.client.Holiday
import com.mrtt.client.LookBackdrop
import com.mrtt.client.LookPicture
import com.mrtt.client.LookSettings
import com.mrtt.client.LookShare
import com.mrtt.client.LookStore
import com.mrtt.client.LookTheme
import com.mrtt.client.PictureCrop
import com.mrtt.client.SettingsStore
import com.mrtt.client.SharedLook
import com.mrtt.client.getAppColorScheme
import com.mrtt.client.rememberBlurred
import com.mrtt.client.rememberLookPicture
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.time.MonthDay
import kotlin.math.max
import kotlin.math.roundToInt

private fun toast(context: Context, text: String) = Toast.makeText(context, text, Toast.LENGTH_SHORT).show()

@Composable
private fun rememberLookTheme(store: SettingsStore): LookTheme {
    val mode by store.themeMode.collectAsStateWithLifecycle(initialValue = "system")
    val palette by store.themePalette.collectAsStateWithLifecycle(initialValue = "mrtt")
    val dynamic by store.isDynamicColor.collectAsStateWithLifecycle(initialValue = false)
    return LookTheme(mode, palette, dynamic)
}

/** Всё о виде приложения: фон, кнопка, праздники, своя картинка. */
@Composable
internal fun LookSettingsDialog(store: SettingsStore, onHoliday: () -> Unit, onClose: () -> Unit) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val saved by remember(context) { LookStore.flow(context) }.collectAsStateWithLifecycle()
    val look = saved ?: return
    var holidays by rememberSaveable { mutableStateOf(false) }
    var sharing by remember { mutableStateOf(false) }
    var editing by remember { mutableStateOf<Bitmap?>(null) }
    var received by remember { mutableStateOf<SharedLook?>(null) }
    var mine by remember { mutableStateOf(LookShare.hasMine(context)) }
    fun change(block: (LookSettings) -> LookSettings) = LookStore.update(context, block)
    fun open(uri: Uri) {
        scope.launch {
            val bitmap = withContext(Dispatchers.IO) { runCatching { LookPicture.decode(context, uri) }.getOrNull() }
            if (bitmap == null) toast(context, "Не удалось открыть картинку") else editing = bitmap
        }
    }
    // Системный выбор фото: доступа ко всей галерее у MRTT нет.
    val pick = rememberLauncherForActivityResult(ActivityResultContracts.PickVisualMedia()) { uri -> uri?.let(::open) }
    val openLook = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) scope.launch {
            val result = withContext(Dispatchers.IO) { runCatching { LookShare.parseFile(context, uri, LookStore.get(context)) }.getOrNull() }
            if (result == null) toast(context, "Это не оформление MRTT") else received = result
        }
    }

    MrttDialog(onDismissRequest = onClose, title = { Text("Фон, кнопка и праздники", fontWeight = FontWeight.Bold) }, text = {
        Column {
            MrttToggle("Фон по времени суток", look.timeOfDay) { on -> change { it.copy(timeOfDay = on) } }
            MrttToggle("Живая скорость", look.liveSpeed) { on -> change { it.copy(liveSpeed = on) } }
            MrttToggle("Цвет сервиса", look.serviceColor) { on -> change { it.copy(serviceColor = on) } }
            MrttToggle("Планета", look.planet) { on -> change { it.copy(planet = on) } }
            HorizontalDivider()
            SettingsAction(if (look.picture) "Сменить картинку на фоне" else "Своя картинка на фон") {
                pick.launch(PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly))
            }
            if (look.picture) {
                SettingsAction("Настроить картинку") {
                    scope.launch { editing = withContext(Dispatchers.IO) { LookPicture.load(context) } }
                }
                SettingsAction("Вернуть обычный фон") { change { it.copy(picture = false) } }
            }
            HorizontalDivider()
            MrttToggle("Праздничное оформление", look.holidays) { on -> change { it.copy(holidays = on) } }
            if (look.holidays) {
                MrttToggle("Праздничный фон", look.holidayBackground) { on -> change { it.copy(holidayBackground = on) } }
                MrttToggle("Праздничная кнопка", look.holidayButton) { on -> change { it.copy(holidayButton = on) } }
                MrttToggle("Праздничный виджет и плитка", look.holidayWidget) { on -> change { it.copy(holidayWidget = on) } }
                MrttToggle("Праздничный значок", look.holidayIcon == true) { on -> change { it.copy(holidayIcon = on) } }
                if (look.holidayIcon == true) Text(
                    "Значок меняется, когда MRTT закрыт. На некоторых телефонах он при этом переезжает на другое место.",
                    style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                SettingsAction("Какие праздники", Holiday.byId(look.chosen)?.let { "выбран «${it.title}»" }
                    ?: "по дате, ${Holiday.entries.size - look.holidaysOff.size} из ${Holiday.entries.size}") { holidays = true }
            }
            HorizontalDivider()
            SettingsAction("Поделиться оформлением") { sharing = true }
            SettingsAction("Открыть оформление из файла") { openLook.launch(arrayOf("*/*")) }
            if (mine) SettingsAction("Вернуть моё оформление") {
                scope.launch {
                    LookShare.restore(context, store)
                    mine = false
                    toast(context, "Прежний вид возвращён")
                }
            }
        }
    }, confirmButton = { Button(onClick = onClose) { Text("Готово") } })

    if (holidays) HolidayListDialog(look, ::change, onChoose = { holiday ->
        val withIcon = look.choose(holiday).holidayIcon == true
        change { it.choose(holiday) }
        holidays = false
        toast(context, if (withIcon) "«${holiday.title}» стоит, пока не вернёте «По дате». Значок сменится, когда свернёте MRTT"
            else "«${holiday.title}» стоит, пока не вернёте «По дате». Значок обычный: «Праздничный значок» выключен")
        onHoliday()
    }) { holidays = false }
    if (sharing) ShareLookDialog(look, rememberLookTheme(store)) { sharing = false }
    editing?.let { bitmap -> PictureEditor(bitmap, look) { editing = null } }
    received?.let { shared ->
        ReceivedLookDialog(shared, store) { received = null; mine = LookShare.hasMine(context) }
    }
}

@Composable
private fun HolidayListDialog(look: LookSettings, change: ((LookSettings) -> LookSettings) -> Unit, onChoose: (Holiday) -> Unit, onClose: () -> Unit) {
    MrttDialog(onDismissRequest = onClose, title = { Text("Праздники", fontWeight = FontWeight.Bold) }, text = {
        Column {
            Text(if (look.chosen.isEmpty()) "Отмеченные праздники включаются сами в свои дни. «Выбрать» ставит праздник сразу, в любой день."
                else "Сейчас праздник выбран вручную и сам не сменится.",
                style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            if (look.chosen.isNotEmpty()) SettingsAction("Вернуть «По дате»") { change { it.choose(null) } }
            for (holiday in Holiday.entries) {
                val on = holiday.id !in look.holidaysOff
                Row(Modifier.fillMaxWidth().heightIn(min = 52.dp).clip(MaterialTheme.shapes.medium)
                    .clickable(role = Role.Checkbox) {
                        change { it.copy(holidaysOff = if (on) it.holidaysOff + holiday.id else it.holidaysOff - holiday.id) }
                    }, verticalAlignment = Alignment.CenterVertically) {
                    Image(painterResource(holiday.art), null, Modifier.size(28.dp))
                    Column(Modifier.weight(1f).padding(horizontal = 10.dp)) {
                        Text(holiday.title, style = MaterialTheme.typography.bodyLarge)
                        Text(if (holiday == Holiday.BIRTHDAY && look.birthday.isNotEmpty()) shortDate(look.birthday) else holiday.dates,
                            style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                    TextButton(enabled = look.chosen != holiday.id, onClick = { onChoose(holiday) }) { Text(if (look.chosen == holiday.id) "Выбран" else "Выбрать") }
                    Checkbox(on, onCheckedChange = null)
                }
                if (holiday == Holiday.BIRTHDAY && on) BirthdayField(look.birthday) { date -> change { it.copy(birthday = date) } }
            }
        }
    }, confirmButton = { Button(onClick = onClose) { Text("Готово") } })
}

private fun shortDate(date: String) = date.split('-').let { if (it.size == 2) "${it[1]}.${it[0]}" else date }

/** «ДД.ММ» → «ММ-ДД»; null — такой даты нет. */
internal fun parseBirthday(text: String): String? {
    val part = text.trim().split('.', '/', '-', ' ').filter { it.isNotEmpty() }
    if (part.size != 2) return null
    val day = part[0].toIntOrNull() ?: return null
    val month = part[1].toIntOrNull() ?: return null
    return runCatching { MonthDay.of(month, day) }.getOrNull()?.let { "%02d-%02d".format(it.monthValue, it.dayOfMonth) }
}

@Composable
private fun BirthdayField(saved: String, onSave: (String) -> Unit) {
    var text by remember { mutableStateOf(if (saved.isEmpty()) "" else shortDate(saved)) }
    val wrong = text.length >= 5 && parseBirthday(text) == null
    OutlinedTextField(text, {
        text = it.filter { c -> c.isDigit() || c == '.' }.take(5)
        if (text.isEmpty()) onSave("") else parseBirthday(text)?.takeIf { _ -> text.length >= 4 }?.let(onSave)
    }, Modifier.fillMaxWidth().padding(bottom = 6.dp), label = { Text("Мой день и месяц, например 05.09") }, singleLine = true, isError = wrong,
        supportingText = if (wrong) { { Text("Такой даты нет") } } else null)
}

/** Так будет выглядеть главный экран. */
@Composable
private fun LookSample(look: LookSettings, holiday: Holiday?, picture: Bitmap?, modifier: Modifier) {
    val colors = MaterialTheme.colorScheme
    Box(modifier.clip(RoundedCornerShape(20.dp)).border(1.dp, colors.outlineVariant, RoundedCornerShape(20.dp))) {
        LookBackdrop(Modifier.fillMaxSize(), look, holiday, picture, showPlanet = false)
        Column(Modifier.align(Alignment.Center), horizontalAlignment = Alignment.CenterHorizontally) {
            Box(Modifier.size(64.dp).background(colors.primary.copy(alpha = .18f), CircleShape), contentAlignment = Alignment.Center) {
                Icon(Icons.Filled.PowerSettingsNew, null, tint = colors.primary, modifier = Modifier.size(30.dp))
            }
            Text("Подключено", Modifier.padding(top = 6.dp), color = colors.primary, fontWeight = FontWeight.Bold,
                style = MaterialTheme.typography.bodyMedium)
            Text("↓ 12 МБ/с", color = colors.onSurfaceVariant, style = MaterialTheme.typography.bodySmall)
        }
    }
}

@Composable
private fun sampleRatio(wide: Boolean): Float {
    val screen = LocalConfiguration.current
    val long = max(screen.screenWidthDp, screen.screenHeightDp).coerceAtLeast(1).toFloat()
    val short = minOf(screen.screenWidthDp, screen.screenHeightDp).coerceAtLeast(1).toFloat()
    // У раскрытой книжки экран почти квадратный, а выбор «вертикально или горизонтально» всё равно нужен.
    val ratio = (long / short).coerceAtLeast(1.1f)
    return if (wide) ratio else 1f / ratio
}

@Composable
private fun PictureEditor(bitmap: Bitmap, saved: LookSettings, onClose: () -> Unit) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var draft by remember { mutableStateOf(if (saved.picture) saved else saved.copy(tall = PictureCrop(), wide = PictureCrop())) }
    var wide by remember { mutableStateOf(false) }
    var saving by remember { mutableStateOf(false) }
    val shown = rememberBlurred(bitmap, (draft.pictureBlur * 10).roundToInt() / 10f)
    val ratio = sampleRatio(wide)
    fun move(block: (PictureCrop) -> PictureCrop) {
        draft = if (wide) draft.copy(wide = block(draft.wide)) else draft.copy(tall = block(draft.tall))
    }
    val currentWide by rememberUpdatedState(wide)
    MrttDialog(onDismissRequest = { if (!saving) onClose() }, title = { Text("Картинка на фон", fontWeight = FontWeight.Bold) }, text = {
        Column(verticalArrangement = Arrangement.spacedBy(6.dp), horizontalAlignment = Alignment.CenterHorizontally) {
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                FilterChip(!wide, { wide = false }, { Text("Вертикально") })
                FilterChip(wide, { wide = true }, { Text("Горизонтально") })
            }
            Box(Modifier.heightIn(max = 300.dp).aspectRatio(ratio, matchHeightConstraintsFirst = !wide)
                .pointerInput(bitmap) {
                    detectTransformGestures { _, pan, zoom, _ ->
                        val crop = if (currentWide) draft.wide else draft.tall
                        val next = (crop.zoom * zoom).coerceIn(1f, LookSettings.MAX_ZOOM)
                        val scale = max(size.width / bitmap.width.toFloat(), size.height / bitmap.height.toFloat()) * next
                        val halfX = size.width / (2 * bitmap.width * scale)
                        val halfY = size.height / (2 * bitmap.height * scale)
                        move {
                            PictureCrop(next,
                                (it.x - pan.x / (bitmap.width * scale)).coerceIn(halfX.coerceAtMost(.5f), (1 - halfX).coerceAtLeast(.5f)),
                                (it.y - pan.y / (bitmap.height * scale)).coerceIn(halfY.coerceAtMost(.5f), (1 - halfY).coerceAtLeast(.5f)))
                        }
                    }
                }) {
                LookSample(draft, null, shown ?: bitmap, Modifier.fillMaxSize())
            }
            Text("Двигайте одним пальцем, приближайте двумя", style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant)
            LookSlider("Приблизить", (if (wide) draft.wide else draft.tall).zoom, 1f..LookSettings.MAX_ZOOM) { value -> move { it.copy(zoom = value) } }
            LookSlider("Затемнение", draft.pictureDim, 0f..0.9f) { draft = draft.copy(pictureDim = it) }
            LookSlider("Размытие", draft.pictureBlur, 0f..1f) { draft = draft.copy(pictureBlur = it) }
        }
    }, confirmButton = {
        Button(enabled = !saving, onClick = {
            saving = true
            scope.launch {
                val done = withContext(Dispatchers.IO) { runCatching { LookPicture.write(context, bitmap) }.isSuccess }
                saving = false
                if (!done) { toast(context, "Не удалось сохранить картинку"); return@launch }
                LookStore.update(context) {
                    it.copy(picture = true, pictureDim = draft.pictureDim, pictureBlur = draft.pictureBlur, tall = draft.tall, wide = draft.wide,
                        pictureVersion = System.currentTimeMillis())
                }
                onClose()
            }
        }) { Text("Поставить") }
    }, dismissButton = { OutlinedButton(enabled = !saving, onClick = onClose) { Text("Отмена") } })
}

@Composable
private fun LookSlider(title: String, value: Float, range: ClosedFloatingPointRange<Float>, onChange: (Float) -> Unit) {
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        Text(title, Modifier.width(104.dp), style = MaterialTheme.typography.bodyMedium, maxLines = 1, overflow = TextOverflow.Ellipsis)
        Slider(value.coerceIn(range), onChange, Modifier.weight(1f), valueRange = range)
    }
}

@Composable
private fun ShareLookDialog(look: LookSettings, theme: LookTheme, onClose: () -> Unit) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var askPicture by remember { mutableStateOf(false) }
    val link = remember(look, theme) { LookShare.link(look, theme) }
    val qr by produceState<Bitmap?>(null, link) { value = withContext(Dispatchers.Default) { generateQrCode(link, 600) } }
    fun send(withPicture: Boolean) {
        scope.launch {
            val uri = withContext(Dispatchers.IO) {
                runCatching {
                    FileProvider.getUriForFile(context, "${context.packageName}.fileprovider", LookShare.file(context, look, theme, withPicture))
                }.getOrNull()
            }
            if (uri == null) { toast(context, "Не удалось создать файл"); return@launch }
            val intent = Intent(Intent.ACTION_SEND).setType("application/octet-stream").putExtra(Intent.EXTRA_STREAM, uri)
                .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            intent.clipData = ClipData.newRawUri("MRTT", uri)
            runCatching { context.startActivity(Intent.createChooser(intent, "Поделиться оформлением")) }
        }
    }
    MrttDialog(onDismissRequest = onClose, title = { Text("Поделиться оформлением", fontWeight = FontWeight.Bold) }, text = {
        Column(verticalArrangement = Arrangement.spacedBy(8.dp), horizontalAlignment = Alignment.CenterHorizontally) {
            qr?.let {
                Image(it.asImageBitmap(), "QR-код оформления", Modifier.size(210.dp).background(Color.White, RoundedCornerShape(16.dp)).padding(10.dp))
            }
            Text("Передаются только цвета, фон, кнопка и праздники. Конфиги, пароли, аккаунты и день рождения не передаются.",
                style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            if (look.picture) Text("Картинка в QR и ссылку не помещается. Отправьте её файлом.", style = MaterialTheme.typography.bodySmall)
            OutlinedButton(onClick = {
                (context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager).setPrimaryClip(ClipData.newPlainText("MRTT", link))
                toast(context, "Ссылка скопирована")
            }, modifier = Modifier.fillMaxWidth()) { Text("Скопировать ссылку") }
            OutlinedButton(onClick = { if (look.picture) askPicture = true else send(false) }, modifier = Modifier.fillMaxWidth()) { Text("Отправить файлом") }
        }
    }, confirmButton = { Button(onClick = onClose) { Text("Готово") } })
    if (askPicture) MrttDialog(onDismissRequest = { askPicture = false }, title = { Text("Отправить вместе с фото?") },
        text = { Text("Место и дата съёмки из фото уже убраны.") },
        confirmButton = { Button(onClick = { askPicture = false; send(true) }) { Text("С фото") } },
        dismissButton = { OutlinedButton(onClick = { askPicture = false; send(false) }) { Text("Без фото") } })
}

/** Сначала показать, как это выглядит, и только потом ставить. */
@Composable
internal fun ReceivedLookDialog(shared: SharedLook, store: SettingsStore, onClose: () -> Unit) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val current = rememberLookTheme(store)
    var saving by remember { mutableStateOf(false) }
    val picture = rememberBlurred(shared.picture, shared.look.pictureBlur)
    val dark = when (shared.theme.mode) {
        "dark" -> true
        "light" -> false
        else -> androidx.compose.foundation.isSystemInDarkTheme()
    }
    val screen = LocalConfiguration.current
    MrttDialog(onDismissRequest = { if (!saving) onClose() }, title = { Text("Поставить это оформление?", fontWeight = FontWeight.Bold) }, text = {
        Column(verticalArrangement = Arrangement.spacedBy(8.dp), horizontalAlignment = Alignment.CenterHorizontally) {
            MaterialTheme(colorScheme = getAppColorScheme(shared.theme.palette, dark), typography = MaterialTheme.typography, shapes = MaterialTheme.shapes) {
                val wide = screen.screenWidthDp > screen.screenHeightDp
                LookSample(shared.look, shared.look.holidayOn(), picture,
                    Modifier.heightIn(max = 300.dp).aspectRatio(sampleRatio(wide), matchHeightConstraintsFirst = !wide))
            }
            if (shared.partial) Text("В этой версии MRTT есть не всё из этого оформления. Остальное поставится.", style = MaterialTheme.typography.bodySmall)
            Text("Прежний вид можно вернуть в настройках: «Вернуть моё оформление».", style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
    }, confirmButton = {
        Button(enabled = !saving, onClick = {
            saving = true
            scope.launch {
                try {
                    withContext(Dispatchers.IO) { LookShare.apply(context, store, shared, current) }
                    toast(context, "Оформление поставлено")
                } catch (e: CancellationException) { throw e }
                catch (_: Exception) { toast(context, "Не удалось поставить оформление") }
                onClose()
            }
        }) { Text("Поставить") }
    }, dismissButton = { OutlinedButton(enabled = !saving, onClick = onClose) { Text("Отмена") } })
}

/** Один раз: на некоторых рабочих столах значок при смене переезжает, поэтому сначала спрашиваем. */
@Composable
internal fun HolidayIconQuestion(holiday: Holiday, onAnswer: (Boolean) -> Unit) {
    MrttDialog(onDismissRequest = { onAnswer(false) }, title = {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            Image(painterResource(holiday.art), null, Modifier.size(32.dp))
            Text("Менять значок в праздники?", fontWeight = FontWeight.Bold)
        }
    }, text = {
        Text("Сейчас включён праздник «${holiday.title}», и значок MRTT тоже может стать праздничным. Потом вернётся обычный. " +
            "На некоторых телефонах значок при этом переезжает на другое место или выходит из папки.")
    }, confirmButton = { Button(onClick = { onAnswer(true) }) { Text("Менять") } },
        dismissButton = { OutlinedButton(onClick = { onAnswer(false) }) { Text("Не менять") } })
}
