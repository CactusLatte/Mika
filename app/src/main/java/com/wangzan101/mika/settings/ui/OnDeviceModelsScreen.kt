package com.wangzan101.mika.settings.ui

import com.wangzan101.mika.diag.MikaLog
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.ui.Alignment
import androidx.compose.ui.graphics.Color
import androidx.compose.material3.Text
import com.wangzan101.mika.ui.theme.MikaTheme
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.unit.sp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import com.wangzan101.mika.R
import com.wangzan101.mika.about.DownloadPhase
import com.wangzan101.mika.download.DownloadProgress
import com.wangzan101.mika.i18n.tr
import com.wangzan101.mika.photosearch.AndroidEngine
import com.wangzan101.mika.photosearch.EmbeddingModel
import com.wangzan101.mika.photosearch.EmbeddingModelDownloader
import com.wangzan101.mika.settings.FeatureFlags
import com.wangzan101.mika.ui.components.ButtonKind
import com.wangzan101.mika.ui.components.ButtonSize
import com.wangzan101.mika.ui.components.GroupCard
import com.wangzan101.mika.ui.components.ListRow
import com.wangzan101.mika.ui.components.MikaButton
import com.wangzan101.mika.ui.components.PageScaffold
import com.wangzan101.mika.ui.components.RowValue

/** 端侧模型页:一个模型列表,每项 = 模型文件名 + 下载按钮(已安装则显示「已安装」)。 */
@Composable
fun OnDeviceModelsScreen(onBack: () -> Unit) {
    val context = LocalContext.current
    val downloader = EmbeddingModelDownloader.get(context)
    val progress by downloader.progress()
        .collectAsState(DownloadProgress(DownloadPhase.Idle, 0, -1))
    val installed = remember(context) { EmbeddingModel.installed(context) }
    val outOfSpace =
        !installed && progress.phase == DownloadPhase.Idle &&
            EmbeddingModel.freeSpace(context) < EmbeddingModel.MIN_FREE

    LaunchedEffect(progress.phase, progress.error) {
        if (progress.phase == DownloadPhase.Failed) {
            MikaLog.w("MikaOnDeviceModel", "download failed: ${progress.error?.message}")
        }
    }

    val flags = remember(context) { FeatureFlags.get(context) }
    val cpuOnly = remember(context) { mutableStateOf(flags.embeddingCpuOnly()) }

    PageScaffold(stringResource(R.string.settings_on_device_models), onBack) {
        GroupCard {
            ListRow(null, tr(R.string.on_device_models_accel_title)) {}
            val selection = if (cpuOnly.value) 1 else 0
            // 灰色底 + 白色选中块的即时两档选择:点击后该档立刻变白,另一档变灰
            Row(
                Modifier.fillMaxWidth()
                    .padding(start = 16.dp, end = 16.dp, bottom = 12.dp)
                    .background(MikaTheme.colors.fill, RoundedCornerShape(8.dp))
                    .clip(RoundedCornerShape(8.dp))
                    .padding(2.dp),
            ) {
                listOf(tr(R.string.on_device_models_accel_auto), tr(R.string.on_device_models_accel_cpu)).forEachIndexed { i, label ->
                    val on = i == selection
                    val press = remember { MutableInteractionSource() }
                    Box(
                        Modifier.weight(1f).height(30.dp)
                            .background(if (on) Color.White else Color.Transparent, RoundedCornerShape(6.dp))
                            .clip(RoundedCornerShape(6.dp))
                            .clickable(
                                interactionSource = press,
                                indication = null,
                                onClick = {
                                    cpuOnly.value = i == 1
                                    flags.setEmbeddingCpuOnly(cpuOnly.value)
                                    AndroidEngine.get(context).resetForAccelerator()
                                },
                            ),
                        contentAlignment = Alignment.Center,
                    ) {
                        Text(
                            label,
                            color = if (on) MikaTheme.colors.ink else MikaTheme.colors.ink2,
                            fontSize = 13.sp,
                        )
                    }
                }
            }
        }
        GroupCard {
            ListRow(null, EmbeddingModel.DISPLAY_NAME, first = true) {
                when (progress.phase) {
                    DownloadPhase.Downloading -> RowValue(tr(R.string.on_device_models_downloading, "${percents(progress.doneBytes, progress.totalBytes)}%"))
                    DownloadPhase.Ready -> RowValue(tr(R.string.on_device_models_installed))
                    DownloadPhase.Failed -> RowValue(tr(R.string.on_device_models_failed,
                        progress.error?.message?.take(40) ?: "unknown"))
                    else -> if (installed) {
                        RowValue(tr(R.string.on_device_models_installed))
                    } else {
                        MikaButton(
                            tr(R.string.on_device_models_download),
                            { downloader.start() },
                            kind = ButtonKind.Text,
                            size = ButtonSize.Small,
                            enabled = !outOfSpace,
                        )
                    }
                }
            }
            if (outOfSpace) {
                ListRow(null, tr(R.string.on_device_models_need_space)) {}
            }
            if (progress.phase == DownloadPhase.Downloading) {
                MikaButton(tr(R.string.cancel), downloader::cancel, kind = ButtonKind.Text, size = ButtonSize.Small)
            }
        }
    }
}

private fun percents(done: Long, total: Long): Int =
    if (total <= 0) 0 else ((done * 100) / total).toInt().coerceIn(0, 100)
