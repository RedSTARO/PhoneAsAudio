package dev.redstar.phoneasaudio.ui.main

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.*
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import dev.redstar.phoneasaudio.BridgeState
import dev.redstar.phoneasaudio.CalibrationStatus
import dev.redstar.phoneasaudio.Check
import dev.redstar.phoneasaudio.Phase
import dev.redstar.phoneasaudio.R
import kotlin.math.roundToInt

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun CalibrationControl(
    state: BridgeState, onCalibrate: () -> Unit, onCancel: () -> Unit, onUndo: () -> Unit,
) {
    val status = state.calibration
    Surface(shape = RoundedCornerShape(28.dp, 28.dp, 6.dp, 6.dp), color = MaterialTheme.colorScheme.surfaceContainerLowest) {
        Column(Modifier.fillMaxWidth().padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            if (status != null) CalibrationReport(status)
            val button = Modifier.heightIn(min = 48.dp)
            if (status?.running == true) {
                FilledTonalButton(onClick = onCancel, enabled = !status.cancelling, modifier = button.fillMaxWidth()) {
                    Text(if (status.cancelling) "正在取消" else "取消校准")
                }
            } else {
                calibrationHint(state)?.let { TuningHint(it) }
                // A failed retry may still have a previous successful calibration to undo.
                val undo = state.canUndoCalibration
                val padding = PaddingValues(horizontal = 16.dp, vertical = 8.dp)
                FlowRow(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.CenterHorizontally),
                    verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    FilledTonalButton(onClick = onCalibrate, enabled = state.canCalibrate, contentPadding = padding,
                        modifier = if (undo) button else button.fillMaxWidth()) {
                        Icon(painterResource(R.drawable.ic_wave), null, Modifier.size(ButtonDefaults.IconSize))
                        Spacer(Modifier.width(ButtonDefaults.IconSpacing))
                        Text("自动校准", fontWeight = FontWeight.SemiBold)
                    }
                    if (undo) OutlinedButton(onClick = onUndo, modifier = button, contentPadding = padding) {
                        Text("撤销上次校准")
                    }
                }
            }
        }
    }
}

@Composable
private fun CalibrationReport(status: CalibrationStatus) {
    val colors = MaterialTheme.colorScheme
    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        Text(status.title, Modifier.weight(1f).semantics { heading(); liveRegion = LiveRegionMode.Polite },
            style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold,
            color = if (status.running || status.success) colors.primary else colors.onSurface)
        if (status.running) {
            Text("${(status.progress * 100).roundToInt()}%", Modifier.clearAndSetSemantics { },
                style = MaterialTheme.typography.labelLarge, color = colors.primary)
        }
    }
    if (status.running) {
        LinearProgressIndicator(progress = { status.progress }, modifier = Modifier.fillMaxWidth().semantics {
            contentDescription = if (status.local) "本机校准进度" else "USB 校准进度"
        })
    }
    if (status.success) {
        val latency = status.totalLatencyMs
        Surface(color = colors.primaryContainer, shape = RoundedCornerShape(18.dp)) {
            Column(Modifier.fillMaxWidth().semantics(mergeDescendants = true) { }
                .padding(horizontal = 16.dp, vertical = 12.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Text("手机端总延迟（估算）", style = MaterialTheme.typography.labelLarge)
                Text(latency?.let { "约 $it ms" } ?: "暂无法估算",
                    style = if (latency == null) MaterialTheme.typography.titleMedium else MaterialTheme.typography.headlineSmall,
                    fontWeight = FontWeight.Bold)
                Text(if (latency != null) "应用入队 → 系统预计输出，不含电脑和 USB 传输。"
                    else "系统未提供稳定的播放时间戳。平均待播量不等于总延迟。",
                    style = MaterialTheme.typography.bodySmall)
            }
        }
    }
    Text(status.detail, style = MaterialTheme.typography.bodyMedium)
}

// The last report can outlive the USB session. Describe the next test using the current route.
private fun calibrationHint(state: BridgeState): String? = when {
    state.check == Check.RECOVERY -> "请先恢复 USB。"
    !state.speaker -> if (state.phase == Phase.IDLE) "开启「播放电脑声音」后即可校准。"
        else "请先停止声卡，再开启「播放电脑声音」。"
    state.phase == Phase.WAITING -> "连接电脑并开始播放后即可校准。"
    state.phase == Phase.SUSPENDED -> "请唤醒电脑并继续播放。"
    state.phase == Phase.CONNECTED && state.playbackInfo == null -> "请先在电脑上选择 PhoneAsAudio 并持续播放音乐。"
    !state.canCalibrate -> if (state.phase == Phase.IDLE) "请先检查「音频参数」。" else "请等待当前操作完成。"
    state.phase == Phase.CONNECTED -> "实测 USB 音频时，手机播放会暂时静音。请让电脑持续播放约 30 秒，勿切换输出设备。"
    state.calibration?.local == true -> null
    else -> "静音试测系统默认输出，估算本机稳定的低延迟设置。无需连接电脑或授权。"
}
