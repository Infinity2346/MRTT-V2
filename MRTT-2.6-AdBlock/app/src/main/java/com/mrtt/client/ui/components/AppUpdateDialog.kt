package com.mrtt.client.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Update
import androidx.compose.material.icons.filled.Close
import androidx.compose.material3.IconButton
import androidx.compose.material3.Button
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.Dispatchers
import com.mrtt.client.DownloadState
import com.mrtt.client.downloadUpdate
import com.mrtt.client.installApk
import com.mrtt.client.installedReleaseTag
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import com.mrtt.client.AppReleaseInfo
import com.mrtt.client.releaseTitle

@Composable
internal fun AppUpdateDialog(
    release: AppReleaseInfo,
    onClose: () -> Unit,
    onPostpone: () -> Unit,
    onSkip: () -> Unit,
    onUpdate: () -> Unit
) {
    val downloads by DownloadTasks.entries.collectAsStateWithLifecycle()
    val updateTitle = "Обновление: ${releaseTitle(release.versionTag)}"
    val currentDownload = downloads[DownloadTasks.UPDATE]
    val downloadState = currentDownload?.takeIf {
        it.title == updateTitle || it.state is DownloadState.Downloading || it.state == DownloadState.Cancelling
    }?.state ?: DownloadState.Idle
    val context = LocalContext.current
    
    Dialog(
        onDismissRequest = onClose,
        properties = DialogProperties(
            usePlatformDefaultWidth = false,
            dismissOnBackPress = true,
            dismissOnClickOutside = false
        )
    ) {
        CloseOnEscape(onClose)
        Surface(
            shape = RoundedCornerShape(28.dp),
            color = MaterialTheme.colorScheme.surface,
            contentColor = MaterialTheme.colorScheme.onSurface,
            tonalElevation = 8.dp,
            modifier = Modifier.widthIn(max = 480.dp).fillMaxWidth(0.92f)
                .heightIn(max = (LocalConfiguration.current.screenHeightDp - 40).coerceAtLeast(160).dp)
        ) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 22.dp, vertical = 20.dp),
                verticalArrangement = Arrangement.spacedBy(14.dp)
            ) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Icon(
                        imageVector = Icons.Default.Update,
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.primary,
                        modifier = Modifier.size(20.dp)
                    )
                    Column(Modifier.weight(1f).padding(start = 10.dp), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                        Text(
                            text = "Есть ${releaseTitle(release.versionTag)}",
                            style = MaterialTheme.typography.titleMedium,
                            fontWeight = FontWeight.Bold,
                            color = MaterialTheme.colorScheme.primary
                        )
                        Text(
                            text = "Установлена ${releaseTitle(installedReleaseTag)}",
                            style = MaterialTheme.typography.bodyMedium,
                            fontWeight = FontWeight.SemiBold,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                    IconButton(onClick = onClose) { Icon(Icons.Filled.Close, "Закрыть окно") }
                }

                Column(Modifier.weight(1f, fill = false).heightIn(max = 260.dp).verticalScroll(rememberScrollState()),
                    verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    if (release.serverUpdate) Text(
                        "Обновите и сервер: без этого часть нового не заработает.",
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.error,
                    )
                    if (release.releaseNotes.isNotBlank()) Text(
                        text = release.releaseNotes,
                        style = MaterialTheme.typography.bodySmall,
                        lineHeight = 18.sp,
                    )
                }

                if (release.isPrerelease) {
                    Text(
                        text = "Предрелиз (beta)",
                        style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.tertiary,
                    )
                }

                HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.35f))

                when (val state = downloadState) {
                    DownloadState.Idle, DownloadState.Cancelled, is DownloadState.Error -> {
                        if (state == DownloadState.Cancelled) Text("Загрузка отменена", style = MaterialTheme.typography.bodySmall)
                        if (state is DownloadState.Error) {
                            Text("Ошибка загрузки: ${state.message}", color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall)
                        }
                        TextButton(onClick = onSkip, modifier = Modifier.fillMaxWidth()) { Text("Пропустить эту") }
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(12.dp)
                        ) {
                            OutlinedButton(
                                onClick = onPostpone,
                                modifier = Modifier
                                    .weight(1f)
                                    .heightIn(min = 50.dp),
                                shape = RoundedCornerShape(22.dp)
                            ) {
                                Text("Позже", fontWeight = FontWeight.SemiBold)
                            }
        
                            Button(
                                onClick = {
                                    if (release.downloadUrl != null) {
                                        DownloadTasks.start(DownloadTasks.UPDATE, updateTitle) { progress ->
                                            var file: java.io.File? = null
                                            downloadUpdate(context.applicationContext, release)
                                                .flowOn(Dispatchers.IO).collect { result ->
                                                    when (result) {
                                                        is DownloadState.Downloading -> progress(result.progress)
                                                        is DownloadState.Finished -> file = result.file
                                                        is DownloadState.Error -> error(result.message)
                                                        else -> Unit
                                                    }
                                                }
                                            checkNotNull(file)
                                        }
                                    } else {
                                        onUpdate() // Fallback to browser
                                    }
                                },
                                modifier = Modifier
                                    .weight(1f)
                                    .heightIn(min = 50.dp),
                                shape = RoundedCornerShape(22.dp)
                            ) {
                                Text(if (release.downloadUrl != null) "Обновить" else "В браузере", fontWeight = FontWeight.Bold)
                            }
                        }
                    }
                    is DownloadState.Downloading -> DownloadProgress(currentDownload?.title ?: updateTitle, state.progress) {
                        DownloadTasks.stop(DownloadTasks.UPDATE)
                    }
                    DownloadState.Cancelling -> Text("Отмена загрузки…", style = MaterialTheme.typography.bodySmall)
                    is DownloadState.Finished -> {
                        Button(onClick = {
                            state.file?.let { installApk(context, it) }
                            onClose()
                        }) { Text("Установить") }
                    }
                }
            }
        }
    }
}
