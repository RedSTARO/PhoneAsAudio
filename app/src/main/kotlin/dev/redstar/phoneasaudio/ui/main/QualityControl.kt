package dev.redstar.phoneasaudio.ui.main

import android.os.Build
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.*
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.tooling.preview.Preview
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import dev.redstar.phoneasaudio.AudioQuality
import dev.redstar.phoneasaudio.AudioTuning
import dev.redstar.phoneasaudio.BridgeState
import dev.redstar.phoneasaudio.Check
import dev.redstar.phoneasaudio.R
import dev.redstar.phoneasaudio.ui.theme.PhoneAsAudioTheme

@Composable
internal fun QualityControl(state: BridgeState, open: () -> Unit) {
    val colors = MaterialTheme.colorScheme
    Surface(
        onClick = open,
        shape = RoundedCornerShape(6.dp, 6.dp, 28.dp, 28.dp), color = colors.surfaceContainerLowest,
        modifier = Modifier.fillMaxWidth().semantics { role = Role.Button },
    ) {
        Column(Modifier.padding(16.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Box(Modifier.size(48.dp).background(colors.secondaryContainer, RoundedCornerShape(16.dp)),
                    contentAlignment = Alignment.Center) {
                    Icon(painterResource(R.drawable.ic_tune), null, tint = colors.onSecondaryContainer)
                }
                Column(Modifier.weight(1f).padding(horizontal = 12.dp)) {
                    Text("音频参数", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
                    TuningHint(state.quality.label)
                }
                Text(if (state.canChangeQuality) "更改" else "查看",
                    Modifier.background(colors.primaryContainer, RoundedCornerShape(50))
                        .padding(horizontal = 14.dp, vertical = 8.dp), color = colors.onPrimaryContainer,
                    style = MaterialTheme.typography.labelLarge)
            }
            Spacer(Modifier.height(8.dp))
            val t = state.tuning
            TuningHint("目标：起播 ${t.prebufferMs} ms · 播放 ${t.playbackMs} ms · 录音 ${t.recordMs} ms")
            ActualBuffers(state)
            if (state.suggestDefaultQuality) {
                TuningHint("若设备不兼容，可分别将采样率改为 48 kHz、位深改为 16 位。")
            }
        }
    }
}

@Composable
internal fun AudioParametersDialog(
    state: BridgeState, dismiss: () -> Unit, save: (AudioQuality, AudioTuning) -> Unit,
) {
    Dialog(onDismissRequest = dismiss,
        properties = DialogProperties(usePlatformDefaultWidth = false, decorFitsSystemWindows = false)) {
        QualityPanel(state, dismiss, save)
    }
}

@Composable
private fun ActualBuffers(state: BridgeState) {
    val info = listOfNotNull(state.playbackInfo, state.recordInfo)
    if (info.isNotEmpty()) {
        Text("实际：${info.joinToString(" · ")}", style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.primary, fontWeight = FontWeight.Medium)
    }
}

@Composable
private fun QualityPanel(state: BridgeState, dismiss: () -> Unit, save: (AudioQuality, AudioTuning) -> Unit) {
    val colors = MaterialTheme.colorScheme
    Surface(Modifier.fillMaxSize(), color = colors.surface) {
        BoxWithConstraints(Modifier.safeDrawingPadding().imePadding(), contentAlignment = Alignment.TopCenter) {
            val compact = maxHeight < 300.dp
            Column(Modifier.widthIn(max = 600.dp).fillMaxSize().padding(horizontal = if (maxWidth < 360.dp) 12.dp else 20.dp)) {
                if (state.canChangeQuality) {
                    Editor(state, compact, dismiss, save)
                } else {
                    Column(Modifier.weight(1f).verticalScroll(rememberScrollState()),
                        verticalArrangement = Arrangement.spacedBy(12.dp)) {
                        PanelTitle()
                        TuningHint(when {
                            state.check == Check.RECOVERY -> "当前只读。请先恢复 USB，再更改参数。"
                            state.phase.running -> "当前只读。停止声卡后可更改参数。"
                            else -> "当前只读。请等操作结束、声卡停止后再更改参数。"
                        })
                        ActualBuffers(state)
                        state.transportNotice?.let { TuningHint(it) }
                        ReadOnlyValues(state)
                        Spacer(Modifier.height(4.dp))
                    }
                    Button(onClick = dismiss, modifier = Modifier.fillMaxWidth().padding(vertical = 8.dp).heightIn(min = 48.dp)) {
                        Text("关闭")
                    }
                }
            }
        }
    }
}

@Composable
private fun PanelTitle() {
    Text("音频参数", Modifier.padding(top = 16.dp).semantics { heading() },
        style = MaterialTheme.typography.headlineSmall, fontWeight = FontWeight.Bold)
}

@Composable
private fun ColumnScope.Editor(
    state: BridgeState, compact: Boolean, dismiss: () -> Unit, save: (AudioQuality, AudioTuning) -> Unit,
) {
    var rate by rememberSaveable { mutableIntStateOf(state.quality.sampleRate) }
    var depth by rememberSaveable { mutableIntStateOf(state.quality.bitDepth) }
    val quality = AudioQuality(rate, depth)
    val t = state.tuning
    val d = AudioTuning.Default
    val prebuffer = rememberNumber(t.prebufferMs)
    val playback = rememberNumber(t.playbackMs)
    val queue = rememberNumber(t.queueMs)
    val record = rememberNumber(t.recordMs)
    val blocks = rememberNumber(t.micBlocks)
    var fast by rememberSaveable { mutableStateOf(t.lowLatency) }
    var game by rememberSaveable { mutableStateOf(t.gameUsage) }
    val frames = rememberNumber(t.blockFrames)
    val capturePeriods = rememberNumber(t.capturePeriods)
    val playbackPeriods = rememberNumber(t.playbackPeriods)
    val requests = rememberNumber(t.requests)
    val poll = rememberNumber(t.pollMs)
    val feedback = rememberNumber(t.feedbackPpm)
    val draft = AudioTuning(
        prebufferMs = prebuffer.number, playbackMs = playback.number, queueMs = queue.number,
        recordMs = record.number, micBlocks = blocks.number, lowLatency = fast, gameUsage = game,
        blockFrames = frames.number, capturePeriods = capturePeriods.number, playbackPeriods = playbackPeriods.number,
        requests = requests.number, pollMs = poll.number, feedbackPpm = feedback.number,
    )
    val problem = if (AudioQuality.supportsDepth(depth, Build.VERSION.SDK_INT)) draft.error(quality)
        else "24 位和 32 位需要 Android 12 或更高版本"
    val resolved = if (problem == null) draft.effective(quality) else null
    val mismatch = if (draft.prebufferMs in 5..300 && draft.playbackMs in 10..500 && draft.prebufferMs > draft.playbackMs)
        "起播预缓冲不能超过播放缓冲，请调整其中一项" else null
    val framesRange = quality.framesForMs(1)..minOf(480, rate / 100)
    val pollMax = draft.maxPollMs(quality)
    val focus = LocalFocusManager.current
    Column(Modifier.fillMaxWidth().weight(1f).verticalScroll(rememberScrollState()),
        verticalArrangement = Arrangement.spacedBy(12.dp)) {
        PanelTitle()
        TuningHint("保存后，下次启动声卡时生效。各项可单独更改，缓冲大小不代表总延迟。")
        Group("USB 格式", quality.label, R.drawable.ic_wave, state.suggestDefaultQuality) {
            TuningHint("电脑声音和麦克风共用此格式。系统可能重采样。")
            Options("采样率（kHz）", AudioQuality.sampleRates, rate, AudioQuality.Default.sampleRate,
                label = { AudioQuality.khz(it) }) { rate = it }
            Options("PCM 位深", AudioQuality.bitDepths, depth, AudioQuality.Default.bitDepth,
                label = { "$it 位" }, enabled = { AudioQuality.supportsDepth(it, Build.VERSION.SDK_INT) }) { depth = it }
            if (Build.VERSION.SDK_INT < 31) TuningHint("24 位和 32 位需要 Android 12 或更高版本。")
            if (quality.requiresHighSpeed(state.speaker, state.microphone)) {
                TuningHint("此格式需要 USB 2.0 高速或更快的连接。无法识别或断音时，请降低采样率或位深。")
            } else if (quality != AudioQuality.Default) {
                TuningHint("遇到兼容问题时，可尝试 48 kHz、16 位。")
            }
        }
        Group("电脑播放", "起播 ${prebuffer.value} ms · 缓冲 ${playback.value} ms", R.drawable.ic_speaker) {
            TuningHint("电脑 → 手机。起播前先积累音频。缓冲太小可能断音，设备的最低缓冲可能高于设定值。")
            NumberControl("起播预缓冲", prebuffer, 5..300, "ms", d.prebufferMs, conflict = mismatch)
            NumberControl("播放缓冲", playback, 10..500, "ms", d.playbackMs, conflict = mismatch)
            TuningHint("播放缓冲不能小于起播预缓冲。播放队列是等待写入的容量上限。")
            NumberControl("播放队列", queue, 10..500, "ms", d.queueMs)
            LatencySwitch(fast) { fast = it }
            Options("音频用途", listOf(0, 1), if (game) 1 else 0, 0,
                label = { if (it == 0) "媒体" else "游戏" }) { game = it == 1 }
            TuningHint("仅向 Android 声明用途。输出仍跟随系统，不会更改其他参数。")
        }
        Group("手机录音", "缓冲 ${record.value} ms · 队列 ${blocks.value} 块", R.drawable.ic_mic) {
            TuningHint("手机 → 电脑。实际录音缓冲不低于设备支持的最小值。")
            NumberControl("录音缓冲", record, 5..300, "ms", d.recordMs)
            NumberControl("麦克风队列", blocks, 2..32, "块", d.micBlocks)
            TuningHint("队列限制等待发送的录音块数。每块的大小在「USB 传输」中设置。")
        }
        Group("USB 传输", "分块、周期、请求与时钟", R.drawable.ic_tune) {
            TuningHint("每块的帧数范围取决于采样率。自动值按当前参数计算，手动值不会随之改动。")
            NumberControl("每块帧数", frames, framesRange, "帧", 0, auto = true, resolved = resolved?.blockFrames)
            TuningHint("两个方向的 ALSA 缓冲周期数分别设置。周期越少，抵抗传输抖动的余量越小。")
            NumberControl("电脑到手机的周期数", capturePeriods, 4..16, "个", 0,
                auto = true, resolved = resolved?.capturePeriods)
            NumberControl("手机到电脑的周期数", playbackPeriods, 4..16, "个", 0,
                auto = true, resolved = resolved?.playbackPeriods)
            NumberControl("USB 请求数", requests, 2..64, "个", 0, auto = true, resolved = resolved?.requests)
            NumberControl("轮询间隔", poll, 1..pollMax, "ms", 0, auto = true, resolved = resolved?.pollMs)
            TuningHint("轮询间隔不能超过 5 ms。按当前分块和周期数，安全上限为 $pollMax ms。")
            NumberControl("时钟微调", feedback, 0..1000, "ppm", d.feedbackPpm)
            TuningHint("限制 USB 时钟反馈的调整幅度。设为 0 可关闭微调。")
        }
        if (problem != null && compact) ErrorHint(problem)
        Spacer(Modifier.height(4.dp))
    }
    if (problem != null && !compact) ErrorHint(problem)
    Row(Modifier.fillMaxWidth().padding(vertical = if (compact) 4.dp else 8.dp),
        horizontalArrangement = Arrangement.spacedBy(12.dp)) {
        FilledTonalButton(onClick = dismiss, modifier = Modifier.weight(1f).heightIn(min = 48.dp)) { Text("取消") }
        Button(enabled = problem == null, modifier = Modifier.weight(1f).heightIn(min = 48.dp), onClick = {
            focus.clearFocus()
            if (problem == null) save(quality, draft)
        }) { Text("保存") }
    }
}

@Composable
private fun ErrorHint(message: String) {
    Text(message, Modifier.padding(vertical = 4.dp).semantics { liveRegion = LiveRegionMode.Polite },
        color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodyMedium)
}

@OptIn(ExperimentalMaterial3ExpressiveApi::class)
@Composable
private fun Group(
    title: String, summary: String, icon: Int, initiallyExpanded: Boolean = false, content: @Composable () -> Unit,
) {
    var expanded by rememberSaveable { mutableStateOf(initiallyExpanded) }
    val colors = MaterialTheme.colorScheme
    val focus = LocalFocusManager.current
    val angle by animateFloatAsState(if (expanded) 180f else 0f,
        animationSpec = MaterialTheme.motionScheme.fastSpatialSpec(), label = title)
    Surface(shape = RoundedCornerShape(24.dp), color = colors.surfaceContainerLowest) {
        Column {
            Surface(onClick = { focus.clearFocus(); expanded = !expanded },
                color = if (expanded) colors.primaryContainer else colors.surfaceContainerLowest,
                modifier = Modifier.fillMaxWidth().semantics {
                    heading()
                    role = Role.Button
                    stateDescription = if (expanded) "已展开" else "已折叠"
                }) {
                Row(Modifier.padding(16.dp), verticalAlignment = Alignment.CenterVertically) {
                    Icon(painterResource(icon), null, tint = if (expanded) colors.onPrimaryContainer else colors.primary)
                    Column(Modifier.weight(1f).padding(horizontal = 12.dp)) {
                        Text(title, style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold)
                        if (!expanded) TuningHint(summary)
                    }
                    Icon(painterResource(R.drawable.ic_expand), null, modifier = Modifier.rotate(angle))
                }
            }
            if (expanded) Column(Modifier.fillMaxWidth().padding(16.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp)) { content() }
        }
    }
}

@Composable
private fun ReadOnlyValues(state: BridgeState) {
    val t = state.tuning
    val q = state.quality
    val actual = if (t.error(q) == null) t.effective(q) else null
    fun display(value: Int, auto: Int?, unit: String) = when {
        value != 0 -> "$value $unit"
        auto != null -> "自动（$auto $unit）"
        else -> "自动"
    }
    val usage = if (t.gameUsage) "游戏" else "媒体"
    val latency = if (t.lowLatency) "已请求" else "未请求"
    val feedback = if (t.feedbackPpm == 0) "关闭" else "${t.feedbackPpm} ppm"
    val groups = listOf(
        "USB 格式" to q.label,
        "电脑播放" to "起播预缓冲 ${t.prebufferMs} ms · 播放缓冲 ${t.playbackMs} ms\n播放队列 ${t.queueMs} ms\n低延迟：$latency · 音频用途：$usage",
        "手机录音" to "录音缓冲 ${t.recordMs} ms · 麦克风队列 ${t.micBlocks} 块",
        "USB 传输" to listOf(
            "每块帧数：${display(t.blockFrames, actual?.blockFrames, "帧")}",
            "电脑到手机的周期数：${display(t.capturePeriods, actual?.capturePeriods, "个")}",
            "手机到电脑的周期数：${display(t.playbackPeriods, actual?.playbackPeriods, "个")}",
            "USB 请求数：${display(t.requests, actual?.requests, "个")}",
            "轮询间隔：${display(t.pollMs, actual?.pollMs, "ms")}",
            "时钟微调：$feedback",
        ).joinToString("\n"),
    )
    TuningHint("以下为设置值。实际缓冲受设备限制，缓冲大小不代表总延迟。")
    groups.forEach { (title, text) ->
        Surface(shape = RoundedCornerShape(24.dp), color = MaterialTheme.colorScheme.surfaceContainerLowest) {
            Column(Modifier.fillMaxWidth().padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(title, Modifier.semantics { heading() }, style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.Bold, color = MaterialTheme.colorScheme.primary)
                TuningHint(text)
            }
        }
    }
}

@Preview(widthDp = 360, heightDp = 640, locale = "zh-rCN")
@Preview(widthDp = 320, heightDp = 568, fontScale = 1.5f, locale = "zh-rCN")
@Composable
private fun QualityPreview() {
    PhoneAsAudioTheme { QualityPanel(BridgeState(), {}) { _, _ -> } }
}
