package dev.redstar.phoneasaudio.ui.main

import android.os.Build
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.tooling.preview.Preview
import androidx.compose.ui.unit.dp
import dev.redstar.phoneasaudio.AudioQuality
import dev.redstar.phoneasaudio.BridgeState
import dev.redstar.phoneasaudio.R
import dev.redstar.phoneasaudio.ui.theme.PhoneAsAudioTheme

@Composable
internal fun QualityControl(state: BridgeState, onChange: (AudioQuality) -> Unit) {
    var editing by rememberSaveable { mutableStateOf(false) }
    val colors = MaterialTheme.colorScheme
    Surface(
        onClick = { editing = true }, enabled = state.canChangeQuality,
        shape = RoundedCornerShape(6.dp, 6.dp, 28.dp, 28.dp), color = colors.surfaceContainerLowest,
        modifier = Modifier.fillMaxWidth().semantics { role = Role.Button },
    ) {
        Row(Modifier.padding(16.dp), verticalAlignment = Alignment.CenterVertically) {
            Box(Modifier.size(48.dp).background(colors.secondaryContainer, RoundedCornerShape(16.dp)),
                contentAlignment = Alignment.Center) {
                Icon(painterResource(R.drawable.ic_tune), null, tint = colors.onSecondaryContainer)
            }
            Column(Modifier.weight(1f).padding(horizontal = 12.dp)) {
                Text("USB 音质", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
                Text(state.quality.label, style = MaterialTheme.typography.bodyMedium, color = colors.onSurfaceVariant)
            }
            if (state.canChangeQuality) {
                Text("更改", Modifier.background(colors.primaryContainer, RoundedCornerShape(50))
                    .padding(horizontal = 14.dp, vertical = 8.dp), color = colors.onPrimaryContainer,
                    style = MaterialTheme.typography.labelLarge)
            }
        }
    }
    if (state.suggestDefaultQuality) {
        FilledTonalButton(onClick = { onChange(AudioQuality.Default) },
            modifier = Modifier.fillMaxWidth().padding(top = 8.dp)) {
            Text("改用 ${AudioQuality.Default.label}")
        }
    }
    if (editing && state.canChangeQuality) {
        QualityDialog(state, dismiss = { editing = false }) { value ->
            onChange(value)
            editing = false
        }
    }
}

@Composable
private fun QualityDialog(state: BridgeState, dismiss: () -> Unit, apply: (AudioQuality) -> Unit) {
    var rate by rememberSaveable { mutableIntStateOf(state.quality.sampleRate) }
    var depth by rememberSaveable { mutableIntStateOf(state.quality.bitDepth) }
    val draft = AudioQuality(rate, depth)
    AlertDialog(
        onDismissRequest = dismiss,
        title = { Text("USB 音质") },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                Text("电脑声音和麦克风共用此格式，下次启动声卡时生效。")
                Options("采样率（kHz）", AudioQuality.sampleRates, rate, label = { AudioQuality.khz(it) }) { rate = it }
                Options("PCM 位深", AudioQuality.bitDepths, depth, label = { "$it 位" },
                    enabled = { AudioQuality.supportsDepth(it, Build.VERSION.SDK_INT) }) { depth = it }
                if (Build.VERSION.SDK_INT < 31) Text("24 位和 32 位需要 Android 12 或更高版本。")
                Text(when {
                    draft.requiresHighSpeed(state.speaker, state.microphone) ->
                        "需要 USB 2.0 高速或更快的连接。若无法识别或出现断音，请降低采样率或位深。"
                    draft == AudioQuality.Default -> "推荐设置，适合日常播放和通话。"
                    else -> "实际音质取决于手机硬件，系统可能重采样。遇到兼容问题，请改用 48 kHz、16 位。"
                }, style = MaterialTheme.typography.bodyMedium)
                if (draft != AudioQuality.Default) {
                    TextButton(onClick = {
                        rate = AudioQuality.Default.sampleRate
                        depth = AudioQuality.Default.bitDepth
                    }) { Text("恢复推荐值") }
                }
            }
        },
        confirmButton = { Button(onClick = { apply(draft) }) { Text("保存") } },
        dismissButton = { TextButton(onClick = dismiss) { Text("取消") } },
    )
}

@Composable
private fun Options(
    title: String, values: List<Int>, current: Int, label: (Int) -> String,
    enabled: (Int) -> Boolean = { true }, choose: (Int) -> Unit,
) {
    val colors = MaterialTheme.colorScheme
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Text(title, Modifier.semantics { heading() }, color = colors.onSurface,
            style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.SemiBold)
        BoxWithConstraints(Modifier.fillMaxWidth()) {
            val minWidth = 64.dp * LocalDensity.current.fontScale.coerceAtLeast(1f)
            val columns = ((maxWidth + 8.dp) / (minWidth + 8.dp)).toInt().coerceIn(1, 3)
            Column(Modifier.selectableGroup(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                values.chunked(columns).forEach { row ->
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        row.forEach { value ->
                            val selected = current == value
                            val available = enabled(value)
                            Surface(
                                selected = selected, enabled = available, onClick = { choose(value) },
                                modifier = Modifier.weight(1f).heightIn(min = 48.dp).semantics { role = Role.RadioButton },
                                shape = RoundedCornerShape(if (selected) 14.dp else 28.dp),
                                color = if (selected) colors.primary else colors.surfaceContainerLowest,
                                contentColor = when {
                                    !available -> colors.onSurface.copy(alpha = 0.38f)
                                    selected -> colors.onPrimary
                                    else -> colors.onSurface
                                },
                                border = if (selected) null else BorderStroke(1.dp, colors.outlineVariant),
                            ) {
                                Box(Modifier.padding(horizontal = 4.dp, vertical = 8.dp), contentAlignment = Alignment.Center) {
                                    Text(label(value), textAlign = TextAlign.Center,
                                        style = MaterialTheme.typography.labelLarge,
                                        fontWeight = if (selected) FontWeight.Bold else FontWeight.Medium)
                                }
                            }
                        }
                        repeat(columns - row.size) { Spacer(Modifier.weight(1f)) }
                    }
                }
            }
        }
    }
}

@Preview(widthDp = 375, heightDp = 812, locale = "zh-rCN")
@Composable
private fun QualityPreview() {
    PhoneAsAudioTheme { QualityDialog(BridgeState(quality = AudioQuality(96_000, 24)), {}, {}) }
}
