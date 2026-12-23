# USB 声卡 · PhoneAsAudio

在已 Root 的 Android 手机上运行，把手机通过 USB 数据线接到电脑，作为标准 **USB Audio Class 2（UAC2）** 声卡使用。电脑使用系统自带的音频驱动，不需要配套程序、ADB、无线网络或 USB 网络共享。

| 手机上的开关 | 电脑上的设备 | 音频格式 |
| --- | --- | --- |
| 播放电脑声音 | 输出：电脑声音跟随 Android 媒体输出 | 立体声 PCM，采样率和位深可选 |
| 手机麦克风 | 输入：电脑录制手机内置麦克风 | 单声道 PCM，采样率和位深可选 |

可单独开启任意一项，也可以同时开启。当前为 **1.3 测试版**，包名 `dev.redstar.phoneasaudio`。

## 切换播放设备

打开「播放电脑声音」后，电脑音频和普通音乐走同一条系统媒体通道。播放时，应用会显示 Android 报告的当前输出类型。点 **「切换输出」** 或在手机控制中心选择已连接的蓝牙耳机、音箱或手机扬声器。不需要停止声卡，也不用改电脑上的输出设备。

- Android 14 及以上优先打开系统媒体输出选择器；较旧系统或不提供选择器的 ROM 会尝试打开音量面板或声音设置。可选设备由系统决定，应用不主动连接蓝牙、不保存设备标识。
- 有独立耳机接口的手机也能使用系统识别的有线耳机。手机作为 USB 声卡连接电脑时，同一个 USB 口通常不能再以主机模式连接 USB 耳机。
- **断开耳机时声音可能切回外放**，切换前请调低媒体音量。蓝牙编码可能增加延迟。手机端滑块只调整应用的播放增益。
- 选择播放设备不改变麦克风来源。启用「手机麦克风」后，应用仍优先使用手机内置麦克风，而不是耳机话筒。

## 选择音质

先停止声卡，在「音频设置」中点 **USB 音质 → 更改**，分别选择采样率和 PCM 位深，点「保存」后重新启动声卡。播放与麦克风共用一组 USB 参数。设置仅保存在手机本地；点「取消」不改变原设置，点「恢复推荐值」后保存即可回到 **48 kHz / 16 位**。

| 参数 | 可选值 |
| --- | --- |
| 采样率 | 16、24、32、44.1、48、88.2、96、176.4、192 kHz |
| 整数 PCM 位深 | 16 位、24 位（三字节紧密打包）、32 位；24 和 32 位需要 Android 12 或更高版本 |

首次连接建议用 **48 kHz / 16 位**；以音乐为主可试 44.1 kHz。高采样率和高位深会增加带宽与处理负担，手机系统也可能重采样，不能保证内置扬声器或麦克风具备相同的物理精度。176.4 / 192 kHz 以及 88.2 / 96 kHz 的 32 位双向模式请使用 USB 2.0 高速（High Speed）或更快的连接。

每次启动只向电脑公布所选的一种格式。应用先查询已启用方向的 Android 音频缓冲要求，再配置 UAC2、ALSA 和手机端的播放/录音格式，不会在失败后自动切换成另一种音质。电脑可能把新格式当作新设备，这时请在声音设置中重新选择它。若启动失败、断音或录音不可用，请改用推荐值，或只开启一个方向测试。

## 首次使用

1. 在手机上安装已签名的 APK。**先结束文件传输、USB 调试操作和 USB 网络共享**。声卡运行期间，这些 USB 功能会暂时中断；不要在刷机、备份或只能通过有线 ADB 控制手机时切换。
2. 用支持数据传输的 USB 线连接可信电脑。手机应处于 USB 设备模式，而不是 OTG 主机模式。
3. 打开「USB 声卡」，点「Root 与 UAC2」旁的「检测」，在 Root 管理器中授权。这一步只检查，不切换 USB、不录音。检测到 UAC2 只表示发现了现有功能；未检测到也可能只是系统尚未创建它。
4. 选择通道。首次建议只开启「播放电脑声音」，将手机媒体音量调低，点「启动声卡」→「继续启动」。需要麦克风时再开启该通道并允许录音权限。建议允许通知，以便在通知栏停止服务。
5. 等待「已连接电脑」，在电脑的声音设置中选择 **PhoneAsAudio** 或 **USB Audio** 作为输出和/或输入。部分通话软件有独立的设备选择器，也需要切换。电脑不一定会自动更改默认设备。
6. 运行中可调节播放音量，关闭麦克风开关可静音并停止采集。要更改 USB 通道组合，先点「停止声卡」，再切换通道并重新启动。结束时也可以在通知栏点「停止并恢复 USB」。

双向通话时请关闭电脑端的麦克风回放监听，降低扬声器音量，避免回声或啸叫。应用没有专用回声消除器。手机端滑块只改变应用的播放增益，播放还受系统媒体音量和音频路由影响。

## 兼容性

- **手机**：Android 10（API 29）及以上，`arm64-v8a` 或 `x86_64`，有可用的 `su -c`。播放需要可用的媒体输出，录音需要内置麦克风。
- **内核**：启用 USB Gadget、ConfigFS、`CONFIG_USB_CONFIGFS_F_UAC2` 和 ALSA；ConfigFS 位于 `/config/usb_gadget` 或 `/sys/kernel/config/usb_gadget`。必须能识别唯一 USB 设备控制器（UDC），并允许 Root 访问其状态和新建的 `UAC2_Gadget` 声卡节点。
- **电脑**：需要系统原生 UAC2 驱动，例如 Windows 10 1703 及以上、Windows 11、现代 macOS 或 Linux。若系统没有 UAC2 驱动，本应用不会在电脑上安装驱动，也没有 UAC1 回退模式。
- **Root 不能补齐缺少的内核功能**。有些厂商的 USB HAL 会抢回控制器，SELinux 也可能拒绝访问。应用不会关闭 SELinux、修改系统安全策略、刷内核或强行停止系统 USB 服务。手机能接外置 USB 耳机，并不意味着能反过来当 USB 声卡。

## 隐私与恢复

- 麦克风走 Android 的 `AudioRecord` 和正常的录音授权。只播放时无需录音权限。启用麦克风后，应用在检测到电脑打开 USB 输入流且未静音时才请求采集。部分电脑会持续打开输入流，甚至仅打开声音设置就会开始采样。请留意手机的录音指示，不用时静音或停止。
- 应用没有网络权限，不把音频保存到文件。电脑能够接收并自行保存收到的声音。Root 辅助进程只通过管道与应用交换 PCM 和状态，Android 前台服务显示连接状态，并在运行期间保持 CPU 唤醒。
- 应用在独立的 `phoneasaudio` Gadget 中准备音频配置。切换前用 ConfigFS 功能链接名记录原 Gadget 和 UDC，不在对外 USB 字符串中发布它们。原 Gadget 只临时解绑控制器，不拆除原来的 ADB、MTP 等功能。停止后先关闭 ALSA 句柄，再尝试恢复原绑定；原本未绑定时则保持空闲。不写持久系统属性，不设置开机自启。
- 正常停止、已连接后检测到拔线、首次等待电脑超过两分钟或应用心跳丢失时，辅助进程会尝试清理。强行结束进程、厂商 USB 服务干预或内核错误都可能导致恢复不完整。**若 USB 未恢复，打开应用点「恢复 USB」，重新插线；仍无效则重启手机。** 没有待恢复记录时不会切换 USB。为避免影响系统设备，解绑后会保留空闲的 ConfigFS 目录，重启后消失。

### 常见提示

| 提示代码 | 建议 |
| --- | --- |
| `ROOT` / `AUTH_TIMEOUT` / `HELPER` | 检查 Root 管理器授权、架构和安装包是否完整。 |
| `CONFIGFS` / `UDC` / `UAC2` | 检查设备模式、内核功能和访问限制。仅取得 Root 不一定足够。 |
| `QUALITY` / `FORMAT` | 手机音频端或内核无法使用所选格式。尝试 48 kHz / 16 位，再分别测试单向模式。 |
| `USB_SPEED` | 检测到 USB 全速连接，带宽可能不足。直连高速端口或降低采样率、位深。 |
| `BUSY` / `EXISTING` / `BIND` / `LOST` | 关闭 USB 共享和其他 USB 工具，避免切换系统 USB 用途。若反复出现，ROM 可能不允许接管。 |
| `NO_HOST` | 换一条已知支持数据的线，直连电脑端口，检查主机是否支持 UAC2。 |
| `CARD` / `CONTROL` / `CAPTURE` / `PLAYBACK` | 检查内核是否实际提供 UAC2 ALSA 端口，可分别尝试单向模式。 |
| `MIC_PERMISSION` / `RECORD` / `TRACK` | 检查 Android 麦克风权限、全局麦克风开关、媒体音量及其他占用音频的应用。 |
| `PENDING` / `RESTORE` / `UNCERTAIN` / `CONFLICT` | 先尝试「恢复 USB」；遇到配置冲突或恢复失败时重启，不要手动删除系统 Gadget。 |

## 开发与构建

应用使用 Kotlin、Jetpack Compose 和 Material 3 Expressive，支持深浅主题、宽屏双栏、音频电平动效及前台通知。`RootSession` 只启动 APK 自带的固定程序，并限定操作模式。原生程序由 NDK 构建成独立 PIE，打包为 `libphoneaudio.so`，从安装目录运行，不从可写数据目录加载脚本。

```text
电脑输出 → USB OUT → Gadget ALSA capture → Root 管道 → 播放队列 → AudioTrack → 系统媒体输出
电脑输入 ← USB IN  ← Gadget ALSA playback ← Root 管道 ← AudioRecord ← 手机麦克风
```

PC 和 Gadget 的方向相反。原生层负责 ConfigFS、ALSA 非阻塞读写、缓冲及心跳，手机播放和录音仍由应用 UID 完成。USB 和 ALSA 采用 `S16_LE`、`S24_3LE` 或 `S32_LE`，与 Android 相应的整数 PCM 格式一致。使用 Linux `g_audio` 示例的 `1d6b:0101` 作为测试 VID/PID，序列号由通道组合和音频格式决定，不读取手机硬件序列号。正式硬件发行应使用获授权的 VID/PID 和独立的设备标识。

为减少爆音，启动时会尝试加深 UAC2 等时传输请求队列。播放写入和管道收包分线程进行，短写会保留剩余帧。若内核无法分配连续的 ALSA 缓冲区，会在不改变 USB 格式的前提下减少周期数并重试。对支持反馈的 UAC2 内核，应用会根据播放缓冲水位小幅调整给电脑的时钟反馈（±500 ppm）。不强制修改手机全局采样率、媒体设备或音量。

排查断音时可在开发机查看 `adb logcat -s PhoneAsAudio`。持续播放时观察 `USB OUT` 的收帧数、`pipeRetries`、`underruns` 和 `queueDrops` 是否异常。暂停、设备切换和开始播放时的统计不宜直接与稳定播放比较。日志不包含音频样本。

构建环境：JDK 21、Android SDK 37、Build Tools 37.0.0、NDK 29.0.14206865。使用项目 Gradle Wrapper（9.4.1），无需另装 CMake 或 tinyalsa。配置 `ANDROID_HOME` 或本地 SDK 路径后执行：

```sh
./gradlew :app:assembleDebug :app:testDebugUnitTest :app:lintDebug
./gradlew :app:assembleRelease
```

Debug 产物为 `app/build/outputs/apk/debug/app-debug.apk`。Release 开启 R8 和资源压缩，默认生成 `app/build/outputs/apk/release/app-release-unsigned.apk`，须自行签名后安装。随本次工程交付的 `build/PhoneAsAudio-1.3-test.apk` 使用本地 Android 测试证书，不是正式发行签名。

本工作区的 Linux ARM64 环境已提供 QEMU 和适配的 Android SDK/NDK，可用下面的命令代替普通 Gradle 调用。脚本只在检测到对应环境时覆盖 AAPT2，不改全局配置。

```sh
./tools/gradlew-local.sh --max-workers=2 :app:assembleDebug :app:testDebugUnitTest :app:lintDebug :app:assembleRelease
```

### 测试边界

- Kotlin 单元测试覆盖输出设备状态、音质选项、缓冲对齐、通道和权限状态、恢复、分片通信、多位深 PCM 峰值、短写、环形缓冲和模拟时钟偏差。
- Linux x86_64 / ARM64 可运行 `./tests/native/run.sh`。它用 NDK 编译静态测试程序，以内存 ConfigFS、模拟 ALSA 和合成 PCM 测试各档音质、三种通道组合、绑定失败回滚、异常中断恢复、流启停、局部读写、时钟反馈、挂起、拔线和心跳。测试会故意注入内存不足、设备忙、缺少反馈控制和短写错误，以进程退出码和 `PASS` 为准。它不需要 Root，也不会触碰真实 USB 或麦克风。
- **输出验收**：电脑持续播放时，在系统媒体面板切到已连接的蓝牙设备，再切回外放。确认手机显示的设备类型随之更新、电脑上的 USB 声卡没有重新枚举、麦克风启用和静音状态没有变化。设备切换时允许出现系统路由切换造成的短暂停顿。
- **音质验收**：依次测试 48 kHz / 16 位、44.1 kHz / 16 位及设备支持的高位深。每次停止再切换，核对电脑声音设置公布的通道和采样率，检查音调、速度、左右声道及麦克风电平。关闭并重新打开手机应用，检查保存值是否保持。
- **真机验收**：先只测播放，检查免安装枚举及左右声道；再只测录音，对比说话、静音和停止后的输入电平；然后双向运行，检查锁屏、耳返、断续和主机挂起。最后分别用正常停止、拔线结束，确认之前的文件传输或 USB 调试功能可以重新使用。模拟测试不能替代这些步骤。

内核参考：[Android GKI ConfigFS](https://android.googlesource.com/kernel/common/+/refs/heads/android14-6.1/drivers/usb/gadget/configfs.c) · [Android GKI UAC2](https://android.googlesource.com/kernel/common/+/refs/heads/android14-6.1/drivers/usb/gadget/function/f_uac2.c) · [Linux u_audio](https://raw.githubusercontent.com/torvalds/linux/v6.1/drivers/usb/gadget/function/u_audio.c) · [Linux g_audio](https://raw.githubusercontent.com/torvalds/linux/v6.1/drivers/usb/gadget/legacy/audio.c) · [Windows USB Audio 2.0 驱动](https://learn.microsoft.com/windows-hardware/drivers/audio/usb-2-0-audio-drivers)
