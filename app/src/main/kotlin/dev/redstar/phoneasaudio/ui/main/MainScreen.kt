package dev.redstar.phoneasaudio.ui.main

import androidx.compose.animation.core.animateDpAsState
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.tooling.preview.Preview
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import dev.redstar.phoneasaudio.AudioQuality
import dev.redstar.phoneasaudio.BridgeState
import dev.redstar.phoneasaudio.Check
import dev.redstar.phoneasaudio.Phase
import dev.redstar.phoneasaudio.R
import dev.redstar.phoneasaudio.issue
import dev.redstar.phoneasaudio.ui.theme.PhoneAsAudioTheme
import kotlin.math.roundToInt

@Composable
fun MainScreen(
    state: BridgeState,
    onPower: () -> Unit,
    onSpeaker: (Boolean) -> Unit,
    onMicrophone: (Boolean) -> Unit,
    onMute: () -> Unit,
    onVolume: (Int) -> Unit,
    onOutput: () -> Unit,
    onQuality: (AudioQuality) -> Unit,
    onInspect: (Boolean) -> Unit,
    onSettings: () -> Unit,
) {
    val colors = MaterialTheme.colorScheme
    var help by rememberSaveable { mutableStateOf(false) }
    if (help) HelpDialog { help = false }
    Surface(Modifier.fillMaxSize(), color = colors.surface) {
        BoxWithConstraints(Modifier.safeDrawingPadding(), contentAlignment = Alignment.TopCenter) {
            val wide = maxWidth >= 720.dp
            Column(
                Modifier.widthIn(max = if (wide) 1024.dp else 540.dp).fillMaxWidth()
                    .verticalScroll(rememberScrollState())
                    .padding(horizontal = if (wide) 32.dp else 20.dp).padding(top = 12.dp, bottom = 24.dp),
            ) {
                Row(Modifier.fillMaxWidth().padding(bottom = 16.dp), verticalAlignment = Alignment.CenterVertically) {
                    Icon(painterResource(R.drawable.ic_wave), null, Modifier.size(32.dp), tint = colors.primary)
                    Spacer(Modifier.width(10.dp))
                    Text("USB 声卡", Modifier.weight(1f).semantics { heading() }, style = MaterialTheme.typography.headlineSmall,
                        fontWeight = FontWeight.Bold)
                    FilledTonalIconButton(onClick = { help = true }, modifier = Modifier.size(48.dp),
                        colors = IconButtonDefaults.filledTonalIconButtonColors(containerColor = colors.surfaceContainer)) {
                        Icon(painterResource(R.drawable.ic_help), "使用说明", tint = colors.onSurface)
                    }
                }
                val routes = @Composable {
                    RouteControls(state, onSpeaker, onMicrophone, onMute, onVolume, onOutput, onQuality)
                    Spacer(Modifier.height(20.dp))
                    Diagnostics(state, onInspect, onSettings)
                }
                if (wide) {
                    Row(horizontalArrangement = Arrangement.spacedBy(24.dp)) {
                        Box(Modifier.weight(1f)) { Connection(state, onPower) }
                        Column(Modifier.weight(1f)) { routes() }
                    }
                } else {
                    Connection(state, onPower)
                    Spacer(Modifier.height(24.dp))
                    routes()
                }
            }
        }
    }
}

@OptIn(ExperimentalMaterial3ExpressiveApi::class)
@Composable
private fun Connection(state: BridgeState, onPower: () -> Unit) {
    val colors = MaterialTheme.colorScheme
    val phase = state.phase
    val label = when (phase) {
        Phase.IDLE -> when {
            state.check == Check.RECOVERY -> "需要恢复 USB"
            state.error != null -> "连接未完成"
            else -> "尚未启动"
        }
        Phase.AUTHORIZING -> "等待 Root 授权"
        Phase.CHECKING -> "正在检测设备"
        Phase.RESTORING, Phase.STOPPING -> "正在恢复 USB"
        Phase.STARTING -> "正在切换 USB"
        Phase.WAITING -> "等待电脑连接"
        Phase.CONNECTED -> "已连接电脑"
        Phase.SUSPENDED -> "电脑已挂起"
    }
    val detail = when {
        state.error != null -> issue(state.error) + "（${state.error}）"
        phase == Phase.IDLE && state.note != null -> state.note
        phase == Phase.IDLE && !state.speaker && !state.microphone -> "至少开启一个音频通道"
        phase == Phase.IDLE -> "用 USB 数据线连接电脑，再启动声卡"
        phase == Phase.WAITING -> "请接入电脑，等待系统识别声卡"
        phase == Phase.SUSPENDED -> "音频已暂停，唤醒电脑即可继续"
        phase == Phase.CONNECTED -> "在电脑的声音设置中选择 PhoneAsAudio"
        phase == Phase.AUTHORIZING || phase == Phase.CHECKING -> "请在 Root 管理器中允许本应用"
        else -> "请稍候，暂时不要切换 USB 模式"
    }
    val corner by animateDpAsState(if (phase.running) 22.dp else 40.dp,
        animationSpec = MaterialTheme.motionScheme.defaultSpatialSpec(), label = "连接状态")
    Column(
        Modifier.fillMaxWidth().background(colors.primaryContainer, RoundedCornerShape(36.dp))
            .padding(horizontal = 20.dp).padding(top = 16.dp, bottom = 20.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        DeviceArt(phase == Phase.CONNECTED)
        Spacer(Modifier.height(4.dp))
        Text(label, Modifier.semantics { liveRegion = LiveRegionMode.Polite }, color = colors.onPrimaryContainer,
            textAlign = TextAlign.Center, style = MaterialTheme.typography.headlineMedium, fontWeight = FontWeight.Bold)
        Text(detail, Modifier.padding(top = 6.dp, bottom = 20.dp), style = MaterialTheme.typography.bodyMedium,
            color = if (state.error != null) colors.error else colors.onPrimaryContainer, textAlign = TextAlign.Center)
        Button(onClick = onPower, enabled = state.canStart || phase.canStop,
            modifier = Modifier.fillMaxWidth().heightIn(min = 60.dp),
            shape = RoundedCornerShape(corner),
            colors = ButtonDefaults.buttonColors(
                containerColor = if (phase.running) colors.onPrimaryContainer else colors.primary,
                contentColor = if (phase.running) colors.primaryContainer else colors.onPrimary,
            ),
        ) {
            val busy = phase != Phase.IDLE && !phase.running
            if (busy) LoadingIndicator(Modifier.size(28.dp), color = LocalContentColor.current)
            else Icon(painterResource(if (phase.running) R.drawable.ic_stop else R.drawable.ic_power), null)
            Spacer(Modifier.width(10.dp))
            Text(when {
                phase.running -> "停止声卡"
                phase.canStop -> "取消启动"
                busy -> "处理中"
                else -> "启动声卡"
            }, fontSize = 18.sp, fontWeight = FontWeight.SemiBold)
        }
    }
}

@Composable
private fun RouteControls(
    state: BridgeState,
    onSpeaker: (Boolean) -> Unit,
    onMicrophone: (Boolean) -> Unit,
    onMute: () -> Unit,
    onVolume: (Int) -> Unit,
    onOutput: () -> Unit,
    onQuality: (AudioQuality) -> Unit,
) {
    val colors = MaterialTheme.colorScheme
    val idle = state.phase == Phase.IDLE
    Text("音频设置", Modifier.padding(horizontal = 4.dp).semantics { heading() },
        style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold)
    Spacer(Modifier.height(12.dp))
    Surface(shape = RoundedCornerShape(28.dp, 28.dp, 6.dp, 6.dp), color = colors.surfaceContainerLowest) {
        Column {
            Route(R.drawable.ic_speaker, "播放电脑声音", "电脑 → 手机  ·  立体声", state.speaker, idle,
                colors.primaryContainer, colors.onPrimaryContainer, RoundedCornerShape(16.dp), onSpeaker)
            if (state.speaker) {
                // Deliberately separate from the USB endpoint switch. Changing the media
                // output is also available while descriptors are locked for a live stream.
                Row(Modifier.fillMaxWidth().padding(start = 20.dp, end = 16.dp, bottom = 4.dp),
                    verticalAlignment = Alignment.CenterVertically) {
                    Text(state.outputDevice?.let { "当前输出：$it" } ?: "跟随系统媒体输出",
                        Modifier.weight(1f).padding(end = 8.dp).semantics { liveRegion = LiveRegionMode.Polite },
                        style = MaterialTheme.typography.bodyMedium, color = colors.onSurfaceVariant)
                    FilledTonalButton(onClick = onOutput, modifier = Modifier.heightIn(min = 48.dp),
                        contentPadding = PaddingValues(horizontal = 16.dp, vertical = 8.dp)) {
                        Text("切换输出")
                    }
                }
                Row(Modifier.padding(start = 20.dp, end = 20.dp, bottom = 12.dp), verticalAlignment = Alignment.CenterVertically) {
                    Text("音量", style = MaterialTheme.typography.labelLarge, color = colors.onSurfaceVariant)
                    Slider(value = state.volume / 100f, onValueChange = { onVolume((it * 100).roundToInt()) },
                        modifier = Modifier.weight(1f).padding(horizontal = 12.dp).semantics { contentDescription = "电脑声音播放音量" })
                    Text("${state.volume}%", style = MaterialTheme.typography.labelLarge,
                        color = colors.primary, fontWeight = FontWeight.Bold)
                }
            }
        }
    }
    Spacer(Modifier.height(4.dp))
    Surface(shape = RoundedCornerShape(6.dp), color = colors.surfaceContainerLowest) {
        val liveControl = state.phase.running && state.microphone
        Route(R.drawable.ic_mic, "手机麦克风", when {
            state.muted -> "已静音 · 不采集声音"
            state.micLive -> "正在发送到电脑"
            liveControl -> "等待电脑打开录音通道"
            else -> "手机 → 电脑  ·  单声道"
        }, state.microphone && !state.muted, idle || liveControl, colors.tertiaryContainer,
            colors.onTertiaryContainer, CircleShape, if (liveControl) { _ -> onMute() } else onMicrophone)
    }
    Spacer(Modifier.height(4.dp))
    QualityControl(state, onQuality)
    if (state.phase.running) {
        Text("更改 USB 音质或通道需先停止声卡。" + if (state.microphone) "关闭麦克风开关可静音。" else "",
            style = MaterialTheme.typography.bodySmall, color = colors.onSurfaceVariant,
            modifier = Modifier.padding(start = 8.dp, top = 12.dp))
    }
}

@Composable
private fun Route(icon: Int, title: String, subtitle: String, checked: Boolean, enabled: Boolean,
                  background: Color, foreground: Color, shape: Shape, change: (Boolean) -> Unit) {
    val colors = MaterialTheme.colorScheme
    Row(Modifier.fillMaxWidth().toggleable(checked, enabled = enabled, role = Role.Switch, onValueChange = change)
        .padding(horizontal = 16.dp, vertical = 16.dp), verticalAlignment = Alignment.CenterVertically) {
        Box(Modifier.size(48.dp).background(if (checked) background else colors.surfaceContainer, shape),
            contentAlignment = Alignment.Center) {
            Icon(painterResource(icon), null, tint = if (checked) foreground else colors.onSurfaceVariant)
        }
        Column(Modifier.weight(1f).padding(horizontal = 12.dp)) {
            Text(title, style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
            Text(subtitle, style = MaterialTheme.typography.bodyMedium, color = colors.onSurfaceVariant)
        }
        Switch(checked = checked, onCheckedChange = null, enabled = enabled)
    }
}

@Composable
private fun Diagnostics(state: BridgeState, inspect: (Boolean) -> Unit, settings: () -> Unit) {
    val colors = MaterialTheme.colorScheme
    val idle = state.phase == Phase.IDLE
    Row(Modifier.fillMaxWidth().background(colors.surfaceContainer, RoundedCornerShape(24.dp))
        .padding(start = 16.dp, top = 10.dp, end = 8.dp, bottom = 10.dp), verticalAlignment = Alignment.CenterVertically) {
        Icon(painterResource(R.drawable.ic_check), null, tint = colors.primary)
        Column(Modifier.weight(1f).padding(horizontal = 12.dp)) {
            Text("Root 与 UAC2", style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.SemiBold)
            Text(when {
                state.phase.running -> "已启用 USB 音频"
                state.check == Check.DETECTED -> "已检测到 UAC2"
                state.check == Check.UNCONFIRMED -> "启动时验证 UAC2"
                state.check == Check.RECOVERY -> "需要恢复 USB"
                else -> "检查设备兼容性"
            }, style = MaterialTheme.typography.bodySmall, color = colors.onSurfaceVariant)
        }
        if (idle) TextButton(onClick = { inspect(state.check == Check.RECOVERY) }) {
            Text(if (state.check == Check.RECOVERY) "恢复 USB" else "检测")
        }
    }
    if (idle && state.error == "MIC_PERMISSION") {
        TextButton(onClick = settings, modifier = Modifier.fillMaxWidth()) { Text("前往系统设置授权") }
    }
    if (idle && state.check != Check.RECOVERY) {
        TextButton(onClick = { inspect(true) }, modifier = Modifier.fillMaxWidth()) { Text("恢复 USB") }
    }
}

@Composable
private fun HelpDialog(dismiss: () -> Unit) {
    AlertDialog(onDismissRequest = dismiss, title = { Text("如何使用 USB 声卡") },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                Text("1. 用 USB 数据线连接电脑，选择音频通道和「USB 音质」，点「启动声卡」并授权。首次建议使用 48 kHz、16 位。")
                Text("2. 在电脑的声音设置中，把输出和输入设备设为 PhoneAsAudio 或 USB Audio。电脑使用自带的 UAC2 驱动。")
                Text("3. 电脑声音跟随系统媒体输出。点「切换输出」或在系统控制中心选择耳机、扬声器等设备，无需停止声卡。耳机断开时，声音可能转为外放。")
                Text("4. 电脑打开录音通道后才采集手机内置麦克风。部分系统会持续打开通道，不使用时请静音或停止。双向通话建议戴耳机，避免回声。")
                Text("5. 在应用或通知中停止声卡。若文件传输或 USB 调试没有恢复，请点「恢复 USB」，仍无效时重启手机。")
                Text("需要已 Root 且支持 ConfigFS、UAC2 Gadget 和 ALSA 的手机。检测不会切换 USB；只有实际连接才能确认兼容性。")
            }
        },
        confirmButton = { TextButton(onClick = dismiss) { Text("知道了") } },
    )
}

@Preview(widthDp = 375, heightDp = 812, locale = "zh-rCN")
@Composable
private fun IdlePreview() = PreviewScreen(BridgeState())

@Preview(widthDp = 412, heightDp = 880, locale = "zh-rCN")
@Composable
private fun ConnectedPreview() = PreviewScreen(BridgeState(phase = Phase.CONNECTED, micLive = true, outputDevice = "蓝牙音频",
    quality = AudioQuality(96_000, 24)), true)

@Preview(widthDp = 840, heightDp = 420, fontScale = 1.3f, locale = "zh-rCN")
@Composable
private fun WidePreview() = PreviewScreen(BridgeState(microphone = false))

@Composable
private fun PreviewScreen(state: BridgeState, dark: Boolean = false) {
    PhoneAsAudioTheme(dark) { MainScreen(state, {}, {}, {}, {}, {}, {}, {}, {}, {}) }
}
