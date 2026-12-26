package dev.redstar.phoneasaudio

import android.content.Context
import android.media.AudioTimestamp
import android.media.AudioTrack
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.Process
import android.os.SystemClock
import android.util.Log
import kotlinx.coroutines.flow.update
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.locks.LockSupport
import kotlin.concurrent.thread
import kotlin.math.roundToInt

/** A live test runs on the existing media writer; never block the pipe reader,
 * change the descriptors, open a recorder, bind a device or change system volume. */
internal object AutoCalibration {
    private val serial = AtomicLong()

    fun start(context: Context) {
        val state = Bridge.state.value
        if (!state.canCalibrate) return
        val local = state.phase == Phase.IDLE
        val request = CalibrationStatus(true, local, "准备校准", "正在检查${state.quality.label} 的播放通道…",
            token = serial.incrementAndGet())
        if (!Bridge.state.compareAndSet(state, state.copy(calibration = request, playbackInfo = null))) return
        if (local) {
            val app = context.applicationContext
            thread(name = "Local playback calibration", isDaemon = true) {
                runCatching { Process.setThreadPriority(Process.THREAD_PRIORITY_AUDIO) }
                run(app, state, request, null, null)
            }
        } else {
            // The endpoint might close between tapping and the writer taking over.
            Handler(Looper.getMainLooper()).postDelayed({
                Bridge.state.update {
                    if (it.calibration?.token == request.token && it.calibration.progress == 0f)
                        it.interruptCalibration("未检测到连续播放，请重试") else it
                }
            }, 3500)
        }
    }

    fun cancel() = Bridge.state.update { state ->
        val c = state.calibration
        if (c?.running != true) state else state.copy(calibration = c.copy(cancelling = true,
            title = "正在取消", detail = "正在释放测试通道…"))
    }

    private class Interrupted(val reason: String) : Exception(reason)

    fun run(context: Context, initial: BridgeState, request: CalibrationStatus, live: PlaybackQueue?, deviceId: Int?) {
        val q = initial.quality
        val session = AudioSessionConfig(q, initial.tuning)
        val queue = live ?: PlaybackQueue(q, session.queueFrames)
        val started = SystemClock.elapsedRealtime()
        fun checkActive() {
            val state = Bridge.state.value
            val c = state.calibration
            if (queue.stopped || c?.token != request.token || !c.running || c.cancelling ||
                initial.phase != state.phase || initial.tuning != state.tuning || initial.quality != state.quality) {
                throw Interrupted("校准已取消")
            }
            if (SystemClock.elapsedRealtime() - started > 45_000) throw Interrupted("校准超时，请重试")
        }
        fun progress(title: String, detail: String, fraction: Float) {
            checkActive()
            Bridge.state.update { state ->
                val c = state.calibration
                if (c?.token != request.token || c.cancelling) state else
                    state.copy(calibration = c.copy(title = title, detail = detail, progress = fraction))
            }
        }
        var producer: Thread? = null
        var message = "校准未完成，请重试"
        try {
            checkActive()
            if (live == null) producer = localFeed(queue, session)
            var routeId = deviceId
            var routeLabel = initial.outputDevice ?: "系统媒体输出"
            val probe = TrackProbe(queue, ::checkActive) { id, type ->
                if (routeId != null && routeId != id) throw Interrupted("输出设备已切换，请重新校准")
                routeId = id
                routeLabel = PhoneAudio.outputLabel(type)
            }
            var tests = 0
            var rechecks = 0
            var steady = false
            val result = PlaybackSearch(q, initial.tuning).find { option, duration ->
                val verify = duration == PlaybackSearch.VERIFY_MS
                val fraction = if (verify) 0.74f + 0.10f * rechecks++ else 0.04f + 0.065f * tests++
                val title = when {
                    verify -> "复验稳定性 · 第 $rechecks 组"
                    tests == 1 -> "测量当前设置"
                    else -> "对比播放缓冲 · 第 $tests 组"
                }
                val detail = "起播 ${option.startMs} ms · 播放 ${option.bufferMs} ms · " +
                    if (option.requestFast) "请求低延迟" else "普通通道"
                progress(title, detail, fraction)
                val reading = try {
                    probe.measure(AudioSessionConfig(q, option.applyTo(initial.tuning)), duration)
                } catch (e: Interrupted) {
                    throw e
                } catch (e: Exception) {
                    Log.w("PhoneAsAudio", "Calibration: candidate unsupported: $option", e)
                    null
                }
                checkActive()
                Log.i("PhoneAsAudio", "Calibration ${if (request.local) "local" else "USB"}: $option -> $reading")
                if (reading != null) {
                    if (!reading.steadyInput(q.sampleRate)) throw Interrupted(
                        if (live != null) "电脑输入不连续，请持续播放再校准" else "本机送帧不稳定，请重试")
                    steady = true
                }
                reading
            }
            checkActive()
            if (result == null) throw Interrupted(when {
                !steady -> "当前输出无法完成测试，请检查音频格式"
                else -> "未找到稳定组合，请检查播放队列或尝试其他采样率"
            })
            val r = result.reading
            val kind = if (request.local) "本机静音" else "USB 连续流"
            val mode = if (r.fast) "低延迟通道" else "普通通道"
            val report = CalibrationStatus(false, request.local, "校准完成，已应用",
                "$kind · $routeLabel · ${q.label}\n" +
                    "实际起播 ${r.actualStartMs} ms · 播放缓冲 ${r.actualBufferMs} ms · $mode\n" +
                    "复验 4.5 秒：无新增欠载或队列丢帧。平均待播 ${r.averagePendingMs.roundToInt()} ms。",
                progress = 1f, success = true, totalLatencyMs = r.totalLatencyMs)
            AudioSettings.calibrated(context, request.token, result.settings, report)
        } catch (e: Interrupted) {
            message = e.reason
        } catch (e: Exception) {
            Log.w("PhoneAsAudio", "Calibration stopped", e)
        } finally {
            if (live == null) {
                queue.stop()
                producer?.let { LockSupport.unpark(it) }
            }
            Bridge.state.update { state ->
                val c = state.calibration
                if (c?.token == request.token) state.interruptCalibration(if (c.cancelling) "校准已取消" else message)
                else state
            }
        }
    }

    /** Produce independently of AudioTrack. A producer paced by write() would
     * hide exactly the 50% throughput collapse this calibration must detect. */
    private fun localFeed(queue: PlaybackQueue, config: AudioSessionConfig) =
        thread(name = "Calibration clock", isDaemon = true) {
            runCatching { Process.setThreadPriority(Process.THREAD_PRIORITY_AUDIO) }
            val silence = ByteArray(config.stereoBytes)
            val start = System.nanoTime()
            var frames = 0L
            while (!queue.stopped) {
                val due = start + frames * 1_000_000_000L / config.quality.sampleRate
                val wait = due - System.nanoTime()
                if (wait > 0) LockSupport.parkNanos(wait) else {
                    queue.offer(silence, silence.size)
                    frames += config.tuning.blockFrames
                }
            }
        }

    private class TrackProbe(
        private val queue: PlaybackQueue, private val checkActive: () -> Unit,
        private val route: (Int, Int) -> Unit,
    ) {
        fun measure(config: AudioSessionConfig, durationMs: Long): PlaybackReading? {
            val track = PlaybackTrack.create(config, allowFallback = false)
            try {
                val q = config.quality
                val limit = PlaybackTrack.setLimit(track, config)
                val prime = PlaybackTrack.prime(track, config, limit)
                var restore = Build.VERSION.SDK_INT < 31 && prime != limit
                check(track.setVolume(0f) == AudioTrack.SUCCESS)
                val block = ByteArray(config.stereoBytes)
                val silence = ByteArray(block.size)
                val writer = PlaybackWriter(q.stereoFrameBytes, prime)
                val meter = CalibrationMeter(q)
                // Only sample during final verification. Every candidate uses a
                // fresh track and frame origin; the report follows the winner.
                val latency = if (durationMs == PlaybackSearch.VERIFY_MS) PresentationLatency(q.sampleRate) else null
                val timestamp = AudioTimestamp()
                var nextTimestamp = 0L
                var written = 0L
                var lastWrite = SystemClock.elapsedRealtime()
                var start = 0L
                var nextSample = 0L
                var nextRoute = 0L
                val send = { offset: Int, count: Int ->
                    // Measure real arrival times without ever playing the user's
                    // samples during a trial, including on an unexpected reroute.
                    track.write(silence, offset, count, AudioTrack.WRITE_NON_BLOCKING).also { n ->
                        if (n > 0) lastWrite = SystemClock.elapsedRealtime()
                    }
                }
                val play = { track.play(); start = SystemClock.elapsedRealtime() }
                val stop = { checkActive(); false }
                val wait = {
                    if (SystemClock.elapsedRealtime() - lastWrite > 550) error("No mixer progress")
                    Thread.sleep(if (config.tuning.lowLatency) 1L else 2L)
                }
                // Never count stale PCM from the previous trial as priming data.
                queue.discardPending()
                var lastInput = SystemClock.elapsedRealtime()
                while (true) {
                    checkActive()
                    val bytes = queue.take(block, 25L)
                    if (bytes < 0) throw Interrupted("播放已停止")
                    if (bytes == 0) {
                        if (SystemClock.elapsedRealtime() - lastInput >= 180) throw Interrupted("音频流中断，请保持连续播放")
                        continue
                    }
                    lastInput = SystemClock.elapsedRealtime()
                    writer.write(bytes, send, play, stop, wait)
                    written += bytes / q.stereoFrameBytes
                    if (!writer.started) continue
                    val now = SystemClock.elapsedRealtime()
                    if (now < nextSample) continue
                    nextSample = now + 3
                    val head = track.playbackHeadPosition.toLong() and 0xffff_ffffL
                    if (restore && head > 0) {
                        track.setBufferSizeInFrames(limit)
                        restore = false
                    }
                    if (now >= nextRoute) {
                        val device = track.routedDevice
                        if (device != null) route(device.id, device.type)
                        else if (now - start > 500) throw Interrupted("未找到播放设备，请重新校准")
                        nextRoute = now + 80
                    }
                    // Suppress route creation and startup transients only. After
                    // warm-up even one new xrun or overflow disqualifies a trial.
                    if (now - start < 350) continue
                    meter.observe(now, head, written, queue.queuedFrames, queue.receivedFrames,
                        queue.discardedFrames, track.underrunCount)
                    if (latency != null && meter.elapsed >= nextTimestamp) {
                        nextTimestamp = meter.elapsed + 500
                        val arrival = queue.latestArrival(written)
                        val available = try { track.getTimestamp(timestamp) } catch (_: RuntimeException) { false }
                        if (available) latency.observe(arrival, written, timestamp.framePosition,
                            timestamp.nanoTime, System.nanoTime())
                    }
                    if (meter.elapsed < durationMs) continue
                    val device = track.routedDevice ?: throw Interrupted("输出设备已断开")
                    route(device.id, device.type)
                    val actual = track.bufferSizeInFrames
                    val threshold = if (Build.VERSION.SDK_INT >= 31) minOf(track.startThresholdInFrames, actual) else prime
                    return meter.reading(threshold, actual, track.performanceMode == AudioTrack.PERFORMANCE_MODE_LOW_LATENCY)
                        ?.copy(totalLatencyMs = latency?.medianMs())
                }
            } finally {
                track.release()
            }
        }
    }
}
