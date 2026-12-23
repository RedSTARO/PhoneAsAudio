package dev.redstar.phoneasaudio

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.media.MediaRouter2
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.core.content.edit
import androidx.core.net.toUri
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.redstar.phoneasaudio.ui.main.MainScreen
import dev.redstar.phoneasaudio.ui.theme.PhoneAsAudioTheme
import kotlinx.coroutines.flow.update

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        val preferences = getSharedPreferences("usb_audio", MODE_PRIVATE)
        val stored = AudioQuality.fromSettings(
            preferences.getInt("sampleRate", AudioQuality.Default.sampleRate),
            preferences.getInt("bitDepth", AudioQuality.Default.bitDepth),
            Build.VERSION.SDK_INT,
        )
        Bridge.state.update { if (it.canChangeQuality) it.copy(quality = stored) else it }
        setContent {
            val state by Bridge.state.collectAsStateWithLifecycle()
            var confirm by rememberSaveable { mutableStateOf(false) }
            val permissions = rememberLauncherForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) {
                BridgeService.startAudio(this)
            }
            PhoneAsAudioTheme {
                MainScreen(
                    state = state,
                    onPower = {
                        if (state.phase.canStop) BridgeService.stopAudio() else confirm = true
                    },
                    onSpeaker = { enabled -> changeRoute { it.copy(speaker = enabled) } },
                    onMicrophone = { enabled -> changeRoute { it.copy(microphone = enabled) } },
                    onMute = { Bridge.state.update { it.copy(muted = !it.muted) } },
                    onVolume = { value -> Bridge.state.update { it.copy(volume = value) } },
                    onOutput = ::showMediaOutput,
                    onQuality = { quality ->
                        val current = Bridge.state.value
                        if (current.canChangeQuality && AudioQuality.supportsDepth(quality.bitDepth, Build.VERSION.SDK_INT)) {
                            Bridge.state.update { it.withQuality(quality) }
                            preferences.edit {
                                putInt("sampleRate", quality.sampleRate)
                                putInt("bitDepth", quality.bitDepth)
                            }
                        }
                    },
                    onInspect = { restore -> BridgeService.inspect(this, restore) },
                    onSettings = {
                        startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, "package:$packageName".toUri()))
                    },
                )
                if (confirm) {
                    AlertDialog(
                        onDismissRequest = { confirm = false },
                        title = { Text("切换为 USB 声卡？") },
                        text = {
                            Text(
                                "USB 音质：${state.quality.label}\n\n需要 Root 权限。文件传输、USB 调试和网络共享会暂时中断，请先结束正在进行的传输。停止后将尝试恢复原 USB 模式。" +
                                    if (state.microphone) "\n\n电脑打开录音通道时，手机会采集并发送麦克风声音。请仅连接可信电脑。" else "",
                                modifier = Modifier.verticalScroll(rememberScrollState()),
                            )
                        },
                        confirmButton = {
                            TextButton(onClick = {
                                confirm = false
                                val requested = buildList {
                                    if (state.microphone) add(Manifest.permission.RECORD_AUDIO)
                                    if (Build.VERSION.SDK_INT >= 33) add(Manifest.permission.POST_NOTIFICATIONS)
                                }.filter { checkSelfPermission(it) != PackageManager.PERMISSION_GRANTED }
                                if (requested.isEmpty()) BridgeService.startAudio(this@MainActivity)
                                else permissions.launch(requested.toTypedArray())
                            }) { Text("继续启动") }
                        },
                        dismissButton = { TextButton(onClick = { confirm = false }) { Text("取消") } },
                    )
                }
            }
        }
    }

    private fun showMediaOutput() {
        // Delegate selection to Android. Never change device preferences or Bluetooth state ourselves.
        if (Build.VERSION.SDK_INT >= 34 && runCatching {
                MediaRouter2.getInstance(this).showSystemOutputSwitcher()
            }.getOrDefault(false)) return
        val opened = runCatching { startActivity(Intent(Settings.Panel.ACTION_VOLUME)) }.isSuccess
        if (!opened) runCatching { startActivity(Intent(Settings.ACTION_SOUND_SETTINGS)) }
        Toast.makeText(this, "也可从系统控制中心切换媒体输出设备", Toast.LENGTH_SHORT).show()
    }

    private fun changeRoute(update: (BridgeState) -> BridgeState) = Bridge.state.update {
        if (it.phase == Phase.IDLE) update(it).copy(error = null, note = null) else it
    }
}
