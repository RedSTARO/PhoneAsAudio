package dev.redstar.phoneasaudio

import android.Manifest
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

class BridgeService : Service() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var active = false

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == STOP) {
            if (active) stopAudio() else stopSelf()
            return START_NOT_STICKY
        }
        if (active) return START_NOT_STICKY
        val state = Bridge.state.value
        if (state.phase != Phase.AUTHORIZING) {
            Bridge.finish(null)
            stopSelf()
            return START_NOT_STICKY
        }
        val notifications = getSystemService(NotificationManager::class.java)
        try {
            notifications.createNotificationChannel(
                NotificationChannel(CHANNEL, "USB 声卡连接", NotificationManager.IMPORTANCE_LOW),
            )
            var types = if (state.speaker || Build.VERSION.SDK_INT == 29) ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK else 0
            if (state.microphone && Build.VERSION.SDK_INT >= 30) {
                types = types or ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE
            }
            ServiceCompat.startForeground(this, NOTIFICATION, notification("正在请求 Root 权限"), types)
        } catch (_: Exception) {
            Bridge.finish("SERVICE")
            stopSelf()
            return START_NOT_STICKY
        }
        active = true
        scope.launch {
            val wake = getSystemService(PowerManager::class.java)
                .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "PhoneAsAudio:USB")
                .apply { setReferenceCounted(false) }
            val renew = launch {
                while (isActive) {
                    wake.acquire(60 * 60_000L)
                    delay(50 * 60_000L)
                }
            }
            val display = launch {
                Bridge.state.map { it.notificationText() }.distinctUntilChanged().collect { text ->
                    if (Build.VERSION.SDK_INT < 33 || checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) ==
                        PackageManager.PERMISSION_GRANTED
                    ) notifications.notify(NOTIFICATION, notification(text))
                }
            }
            val failure = try {
                RootSession(applicationContext, state.mode, state.quality, state.tuning).run()
            } catch (_: Exception) {
                "UNCERTAIN"
            } finally {
                display.cancel()
                renew.cancel()
                if (wake.isHeld) wake.release()
            }
            active = false
            stopForeground(STOP_FOREGROUND_REMOVE)
            stopSelf()
            Bridge.finish(failure)
            scope.cancel()
        }
        return START_NOT_STICKY
    }

    override fun onDestroy() {
        // Let the monitor send Q and wait for the UDC rollback before exiting.
        if (active) stopAudio() else scope.cancel()
        super.onDestroy()
    }

    private fun BridgeState.notificationText(): String = when (phase) {
        Phase.WAITING -> "等待电脑识别 USB 声卡"
        Phase.SUSPENDED -> "电脑已挂起，麦克风已关闭"
        Phase.STOPPING -> "正在恢复 USB 模式"
        Phase.CONNECTED -> when {
            micLive -> "已连接 · 正在向电脑发送麦克风声音"
            muted -> "已连接 · 麦克风已静音"
            microphone -> "已连接 · 等待电脑使用麦克风"
            else -> "已连接 · 仅播放电脑声音"
        }
        else -> "正在启动 USB 声卡"
    }

    private fun notification(message: String): Notification {
        val open = PendingIntent.getActivity(this, 1, Intent(this, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE)
        val stop = PendingIntent.getService(this, 2, Intent(this, BridgeService::class.java).setAction(STOP),
            PendingIntent.FLAG_IMMUTABLE)
        return NotificationCompat.Builder(this, CHANNEL)
            .setSmallIcon(R.drawable.ic_wave).setContentTitle(getString(R.string.app_name))
            .setContentText(message).setContentIntent(open).setOngoing(true).setOnlyAlertOnce(true)
            .setForegroundServiceBehavior(NotificationCompat.FOREGROUND_SERVICE_IMMEDIATE)
            .addAction(0, "停止并恢复 USB", stop).build()
    }

    companion object {
        private const val STOP = "dev.redstar.phoneasaudio.STOP"
        private const val CHANNEL = "audio_bridge"
        private const val NOTIFICATION = 1

        fun startAudio(context: Context) {
            val state = Bridge.state.value
            if (!state.canStart) return
            if (state.microphone && context.checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
                Bridge.finish("MIC_PERMISSION")
                return
            }
            Bridge.state.value = state.copy(phase = Phase.AUTHORIZING, error = null, note = null, muted = false)
            try {
                ContextCompat.startForegroundService(context, Intent(context, BridgeService::class.java))
            } catch (_: Exception) {
                Bridge.finish("SERVICE")
            }
        }

        fun stopAudio() = Bridge.state.update {
            if (it.phase.canStop) it.interruptCalibration("声卡已停止，校准已取消").copy(
                phase = Phase.STOPPING, micLive = false, outputDevice = null,
                playbackInfo = null, recordInfo = null) else it
        }

        fun inspect(context: Context, restore: Boolean) {
            val state = Bridge.state.value
            if (state.phase != Phase.IDLE || state.calibrating) return
            Bridge.state.value = state.copy(phase = if (restore) Phase.RESTORING else Phase.CHECKING,
                error = null, note = null)
            // A one-shot inspection survives rotation, but never opens an audio route.
            val operation = RootSession(context.applicationContext, if (restore) "restore" else "probe")
            CoroutineScope(Dispatchers.Main).launch {
                val failure = try { operation.run() } catch (_: Exception) { "HELPER" }
                Bridge.finish(failure)
            }
        }
    }
}
