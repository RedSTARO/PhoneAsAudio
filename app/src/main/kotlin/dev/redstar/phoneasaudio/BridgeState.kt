package dev.redstar.phoneasaudio

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update

enum class Phase {
    IDLE, CHECKING, RESTORING, AUTHORIZING, STARTING, WAITING, CONNECTED, SUSPENDED, STOPPING;

    val running get() = this == WAITING || this == CONNECTED || this == SUSPENDED
    val canStop get() = running || this == AUTHORIZING || this == STARTING
}

enum class Check { NONE, DETECTED, UNCONFIRMED, RECOVERY }

data class BridgeState(
    val phase: Phase = Phase.IDLE,
    // "speaker" is the USB playback direction, not a physical Android device.
    val speaker: Boolean = true,
    val microphone: Boolean = true,
    val outputDevice: String? = null,
    val quality: AudioQuality = AudioQuality.Default,
    val tuning: AudioTuning = AudioTuning.Default,
    val playbackInfo: String? = null,
    val recordInfo: String? = null,
    val transportNotice: String? = null,
    val calibration: CalibrationStatus? = null,
    val previousPlayback: PlaybackSettings? = null,
    val volume: Int = 75,
    val muted: Boolean = false,
    val micLive: Boolean = false,
    val check: Check = Check.NONE,
    val error: String? = null,
    val note: String? = null,
) {
    val mode: String get() = when {
        speaker && microphone -> "duplex"
        speaker -> "speaker"
        microphone -> "mic"
        else -> error("No audio route selected")
    }

    val mayRecord get() = phase == Phase.CONNECTED && microphone && !muted
    val canStart get() = canChangeQuality && (speaker || microphone) && tuning.error(quality) == null
    val calibrating get() = calibration?.running == true
    val canChangeQuality get() = phase == Phase.IDLE && check != Check.RECOVERY && !calibrating
    val canCalibrate get() = speaker && !calibrating && check != Check.RECOVERY && tuning.error(quality) == null &&
        (phase == Phase.IDLE || (phase == Phase.CONNECTED && playbackInfo != null))
    val canUndoCalibration get() = previousPlayback != null && !calibrating && check != Check.RECOVERY &&
        (phase == Phase.IDLE || phase == Phase.CONNECTED && speaker)
    val suggestDefaultQuality get() = canChangeQuality && quality != AudioQuality.Default &&
        error in setOf("QUALITY", "FORMAT", "USB_SPEED", "BIND", "PLAYBACK", "CAPTURE", "TRACK", "RECORD", "NO_HOST")

    fun withQuality(value: AudioQuality, settings: AudioTuning = tuning): BridgeState =
        if (canChangeQuality && (value != quality || settings != tuning) && settings.error(value) == null)
            copy(quality = value, tuning = settings, error = null, note = null,
                calibration = null, previousPlayback = null) else this

    internal fun interruptCalibration(reason: String): BridgeState = if (calibrating)
        copy(calibration = calibration?.interrupted(reason)) else this

    internal fun completeCalibration(token: Long, next: PlaybackSettings, report: CalibrationStatus): BridgeState {
        val current = calibration ?: return this
        if (!current.running || current.token != token || current.cancelling || report.running || !report.success ||
            !speaker || check == Check.RECOVERY || current.local != report.local ||
            phase != (if (current.local) Phase.IDLE else Phase.CONNECTED)) return this
        val settings = next.applyTo(tuning)
        if (settings.error(quality) != null) return this
        return copy(tuning = settings, calibration = report, playbackInfo = null,
            previousPlayback = if (tuning == settings) previousPlayback else PlaybackSettings(tuning))
    }

    internal fun undoCalibration(): BridgeState {
        val settings = previousPlayback?.applyTo(tuning) ?: return this
        if (!canUndoCalibration || settings.error(quality) != null) return this
        return copy(tuning = settings, previousPlayback = null, playbackInfo = null,
            calibration = CalibrationStatus(false, phase == Phase.IDLE, "已撤销校准",
                "已恢复起播 ${settings.prebufferMs} ms、播放缓冲 ${settings.playbackMs} ms 和原低延迟请求。"))
    }

    fun withPlaybackInfo(value: String?): BridgeState =
        if (phase == Phase.CONNECTED && speaker && playbackInfo != value) copy(playbackInfo = value) else this

    /** Show only known diagnostics from the bundled helper, not arbitrary su output. */
    fun withTransportNotice(line: String): BridgeState {
        if (phase != Phase.STARTING && !phase.running) return this
        val message = when {
            line.startsWith("UAC2: requested req_number=") -> {
                val actual = line.substringAfter(", using ", "").toIntOrNull() ?: return this
                "内核采用了 $actual 个 USB 请求，未更改保存值。"
            }
            line.startsWith("UAC2: req_number unavailable") -> "内核未提供 USB 请求数设置，使用内核默认值。"
            line.startsWith("UAC2: cannot verify req_number") -> "内核未返回实际 USB 请求数。"
            line.startsWith("UAC2 feedback unavailable:") -> "当前内核不支持时钟微调，已在本次连接中停用。"
            line.startsWith("/dev/snd/pcmC") && line.contains("; using period=") -> {
                val geometry = line.substringAfter("; using period=").substringBefore(" (")
                val frames = geometry.substringBefore(" x ").toIntOrNull() ?: return this
                val count = geometry.substringAfter(" x ", "").toIntOrNull() ?: return this
                val poll = line.substringAfterLast("poll=").substringBefore(" ms").toIntOrNull() ?: return this
                val direction = if ("D0c:" in line) "电脑到手机" else "手机到电脑"
                "内核已调整${direction}的缓冲：每周期 $frames 帧，共 $count 个周期，轮询 $poll ms。"
            }
            else -> return this
        }
        return copy(transportNotice = message)
    }

    fun withOutputDevice(label: String?): BridgeState =
        if (phase == Phase.CONNECTED && speaker && outputDevice != label) copy(outputDevice = label) else this

    fun onEvent(event: String): BridgeState {
        if (phase == Phase.STOPPING) return this
        return when (event) {
            "ROOT" -> if (phase == Phase.AUTHORIZING) copy(phase = Phase.STARTING) else this
            "SUPPORTED" -> copy(check = Check.DETECTED, note = "已获得 Root，检测到 UAC2 功能。启动时将验证音频端口。")
            "UNKNOWN" -> copy(check = Check.UNCONFIRMED, note = "已获得 Root，未发现现成的 UAC2 功能。启动时会尝试创建。")
            "CLEAN" -> copy(note = "没有需要恢复的声卡配置，未更改 USB 模式。")
            "PENDING" -> copy(check = Check.RECOVERY, note = "上次的 USB 配置尚未恢复，请先恢复 USB。")
            "UP" -> copy(phase = Phase.CONNECTED, check = Check.DETECTED)
            "WAIT" -> interruptCalibration("连接中断，校准已停止").copy(phase = Phase.WAITING, check = Check.DETECTED, micLive = false,
                outputDevice = null, playbackInfo = null, recordInfo = null)
            "SLEEP" -> interruptCalibration("电脑已挂起，校准已停止").copy(phase = Phase.SUSPENDED, micLive = false, outputDevice = null,
                playbackInfo = null, recordInfo = null)
            "UNPLUGGED" -> interruptCalibration("已断开，校准已停止").copy(phase = Phase.STOPPING, note = "数据线已断开，已停止声卡。", micLive = false,
                outputDevice = null, playbackInfo = null, recordInfo = null)
            else -> this
        }
    }

    fun finished(failure: String?): BridgeState {
        val recovery = failure == "PENDING" || failure == "RESTORE" || failure == "UNCERTAIN"
        val restored = phase == Phase.RESTORING && failure == null
        return interruptCalibration("声卡已停止，校准已取消").copy(
            phase = Phase.IDLE, micLive = false, muted = false, outputDevice = null, error = failure,
            playbackInfo = null, recordInfo = null, transportNotice = null,
            check = when {
                recovery || (check == Check.RECOVERY && !restored) -> Check.RECOVERY
                restored || failure != null -> Check.NONE
                else -> check
            },
            note = if (restored && note == null) "已重新绑定原来的 USB 配置。" else note,
        )
    }
}

/** Process-local UI state. The service, not the Activity, owns the live session. */
object Bridge {
    val state = MutableStateFlow(BridgeState())
    val level = MutableStateFlow(0f)

    fun finish(failure: String?) {
        level.value = 0f
        state.update { it.finished(failure) }
    }
}

fun issue(code: String): String = when (code) {
    "ROOT" -> "未获得 Root 权限。请确认已安装 su，并在 Root 管理器中允许本应用。"
    "AUTH_TIMEOUT" -> "等待 Root 授权超时，请重新授权。"
    "CONFIGFS" -> "无法访问 USB ConfigFS。请检查内核支持和 Root 访问权限。"
    "UDC" -> "未找到唯一可用的 USB 设备控制器。请退出 OTG 主机模式后重试。"
    "BUSY" -> "USB 配置正在使用中，请关闭其他 USB 工具后重试。"
    "CONFLICT" -> "USB 配置与预期不一致，已停止操作。请重启手机后重试。"
    "PENDING" -> "上次的 USB 连接未正常结束，请先恢复 USB。"
    "RESTORE", "UNCERTAIN" -> "无法确认原 USB 模式已恢复。请点「恢复 USB」，若仍失败请重启手机。"
    "CREATE", "LINK", "UNBIND", "BIND" -> "无法切换 USB 模式。请关闭 USB 共享，检查内核或系统是否限制了 USB 切换。"
    "UAC2" -> "无法配置 UAC2。需要启用 CONFIG_USB_CONFIGFS_F_UAC2 的内核，并允许 Root 访问。"
    "FORMAT" -> "USB 声卡无法使用所选音频格式。请检查内核支持或更换音质。"
    "QUALITY" -> "手机的播放或录音通道不支持所选音质，未切换 USB。"
    "USB_SPEED" -> "当前 USB 连接带宽不足。请直连高速 USB 端口或降低音质。"
    "EXISTING" -> "检测到其他 UAC2 声卡，请先停止它再试。"
    "CARD", "CONTROL" -> "找不到可用的 UAC2 声卡或控制端口。请检查内核 ALSA 支持和权限。"
    "CAPTURE" -> "无法读取电脑音频。请检查 UAC2 录制端口，或尝试仅用麦克风。"
    "PLAYBACK" -> "无法向电脑发送音频。请检查 UAC2 播放端口，或关闭麦克风后重试。"
    "NO_HOST" -> "两分钟内未识别到电脑。请检查数据线，避免使用仅充电线。"
    "LOST" -> "系统已重新接管 USB，请重新连接。"
    "MIC_PERMISSION" -> "缺少麦克风权限。请在系统设置中允许，或关闭麦克风后启动。"
    "RECORD" -> "手机麦克风不可用。请检查系统麦克风开关和其他录音应用。"
    "TRACK" -> "无法播放电脑声音。请检查系统媒体输出设备，或降低 USB 音质后重试。"
    "SERVICE" -> "无法开启前台服务。请回到应用并检查系统权限。"
    "HELPER" -> "无法运行音频组件。请检查安装包、手机架构和 Root 执行权限。"
    else -> "音频连接意外中断，请重新连接。"
}
