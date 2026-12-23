package dev.redstar.phoneasaudio

import android.annotation.SuppressLint
import android.content.Context
import android.media.AudioAttributes
import android.media.AudioDeviceInfo
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioRecord
import android.media.AudioRouting
import android.media.AudioTrack
import android.media.MediaRecorder
import android.os.Build
import android.os.Process
import android.os.SystemClock
import android.util.Log
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.isActive
import kotlinx.coroutines.flow.update
import java.io.Closeable
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlin.concurrent.thread
import kotlin.math.sqrt

/** Audio stays under the app UID, subject to Android permissions and privacy controls. */
internal class PhoneAudio(
    context: Context, private val quality: AudioQuality, private val onPlaybackError: () -> Unit,
) : Closeable {
    private val manager = context.getSystemService(AudioManager::class.java)
    private var output: MediaOutput? = null
    private val highest = AtomicInteger(0)
    @Volatile var feedback = 'K'
        private set

    // Owned by the pipe reader. It only copies a packet; the audio service can
    // take tens of milliseconds to open a route or consume its next burst.
    fun play(data: ByteArray, length: Int) {
        val state = Bridge.state.value
        if (state.phase != Phase.CONNECTED || !state.speaker) return
        val active = output ?: MediaOutput().also { output = it }
        active.queue.offer(data, length)
    }

    fun pauseOutput() {
        output?.stop()
        output = null
        feedback = 'K'
        Bridge.state.update { it.withOutputDevice(null) }
    }

    private inner class MediaOutput {
        val queue = PlaybackQueue(quality)
        private val worker = thread(name = "USB media output", isDaemon = true) {
            runCatching { Process.setThreadPriority(Process.THREAD_PRIORITY_AUDIO) }
            try {
                // A route disappearing can invalidate the AudioTrack. Reopen only
                // the media stream, not USB, and never force the new destination.
                var lastRestart = -10_000L
                while (!queue.stopped && Bridge.state.value.phase == Phase.CONNECTED) {
                    try {
                        runPlayback(queue)
                        break
                    } catch (e: OutputDisconnected) {
                        val now = SystemClock.elapsedRealtime()
                        if (now - lastRestart < 3000) throw e
                        lastRestart = now
                        if (!queue.stopped) Bridge.state.update { it.withOutputDevice(null) }
                    }
                }
            } catch (e: Exception) {
                if (!queue.stopped) {
                    Log.w("PhoneAsAudio", "Media output stopped", e)
                    onPlaybackError()
                }
            }
        }

        fun stop() {
            queue.stop()
            worker.join(300)
        }
    }

    private class OutputDisconnected : IllegalStateException("Media output disconnected")

    private fun runPlayback(queue: PlaybackQueue) {
        // No preferred device: Android routes USAGE_MEDIA just like a music player.
        // In particular, never enumerate output devices to pick the phone speaker.
        val min = AudioTrack.getMinBufferSize(quality.sampleRate, STEREO, encoding(quality))
        val target = quality.bufferBytes(min, stereo = true) / quality.stereoFrameBytes
        val result = AudioTrack.Builder()
            .setAudioAttributes(AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_MEDIA)
                .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC).build())
            .setAudioFormat(format(STEREO))
            .setBufferSizeInBytes(target * quality.stereoFrameBytes)
            .setTransferMode(AudioTrack.MODE_STREAM)
            .build()
        // The callback is only a notification. Query the route on the owning
        // thread so a late callback from a released track cannot overwrite it.
        val routeChanged = AtomicBoolean(true)
        val listener = AudioRouting.OnRoutingChangedListener { routeChanged.set(true) }
        try {
            check(result.state == AudioTrack.STATE_INITIALIZED && result.sampleRate == quality.sampleRate &&
                result.audioFormat == encoding(quality))
            result.addOnRoutingChangedListener(listener, null)
            val prime = if (Build.VERSION.SDK_INT >= 31) minOf(quality.sampleRate / 10, result.bufferSizeInFrames)
                else result.bufferSizeInFrames
            if (Build.VERSION.SDK_INT >= 31) result.setStartThresholdInFrames(prime)
            val clock = PlaybackClock(quality.sampleRate)
            var nextObservation = 0L
            val data = ByteArray(quality.stereoBytes)
            var writer = PlaybackWriter(quality.stereoFrameBytes, prime)
            var volume = -1
            var frames = 0L
            var nextRouteCheck = 0L
            var lastReport = SystemClock.elapsedRealtime()
            var lastProgress = lastReport
            val send = { offset: Int, count: Int ->
                val n = result.write(data, offset, count, AudioTrack.WRITE_NON_BLOCKING)
                if (n == AudioTrack.ERROR_DEAD_OBJECT) throw OutputDisconnected()
                if (n > 0) lastProgress = SystemClock.elapsedRealtime()
                n
            }
            val waitForSpace = {
                if (SystemClock.elapsedRealtime() - lastProgress >= 1500) throw OutputDisconnected()
                Thread.sleep(2)
            }
            val stopped = { queue.stopped || Bridge.state.value.phase != Phase.CONNECTED }
            val start = { result.play(); routeChanged.set(true) }
            while (!stopped()) {
                val length = queue.take(data, if (writer.started) 220 else 80)
                if (length < 0 || stopped()) break
                if (length == 0) {
                    if (frames == 0L) continue
                    if (writer.started) {
                        // The computer closed the endpoint. Re-prime the next stream
                        // rather than letting its first packet play on an empty track.
                        result.pause()
                        result.flush()
                        writer = PlaybackWriter(quality.stereoFrameBytes, prime)
                        frames = 0L
                        clock.reset()
                        feedback = 'K'
                        Bridge.state.update { it.withOutputDevice(null) }
                        continue
                    }
                    // A short notification may finish before we reach the start threshold.
                    data.fill(0)
                    do {
                        lastProgress = SystemClock.elapsedRealtime()
                        writer.write(data.size, send, start, stopped, waitForSpace)
                        frames += data.size / quality.stereoFrameBytes
                    } while (!writer.started && !stopped())
                    continue
                }
                val newVolume = Bridge.state.value.volume
                if (newVolume != volume) {
                    result.setVolume(newVolume / 100f)
                    volume = newVolume
                }
                lastProgress = SystemClock.elapsedRealtime()
                writer.write(length, send, start, stopped, waitForSpace)
                frames += length / quality.stereoFrameBytes
                meter(data, 0, length)
                val now = SystemClock.elapsedRealtime()
                val rerouted = writer.started && routeChanged.getAndSet(false)
                if (rerouted) {
                    clock.reset()
                    feedback = 'K'
                }
                if (writer.started && (rerouted || now >= nextRouteCheck)) {
                    val label = runCatching { result.routedDevice?.let { outputLabel(it.type) } }.getOrNull()
                    if (!stopped()) Bridge.state.update { it.withOutputDevice(label) }
                    nextRouteCheck = now + if (label == null) 500 else 5000
                }
                if (writer.started && now >= nextObservation) {
                    clock.observe(frames, result.playbackHeadPosition, result.bufferSizeInFrames, queue.queuedFrames)
                    feedback = clock.command
                    nextObservation = now + 23
                }
                if (now - lastReport >= 5000) {
                    Log.i("PhoneAsAudio", "Media: rate=${quality.sampleRate}, buffer=${result.bufferSizeInFrames}, " +
                        "underruns=${result.underrunCount}, queueDrops=${queue.discardedFrames}, " +
                        "fillMs=${clock.meanMs}, feedback=$feedback")
                    lastReport = now
                }
            }
        } finally {
            feedback = 'K'
            result.removeOnRoutingChangedListener(listener)
            result.release()
        }
    }

    @SuppressLint("MissingPermission") // Activity request + foreground-service permission check
    suspend fun record(requested: () -> Boolean, send: (ByteArray) -> Unit) {
        val route = manager.getDevices(AudioManager.GET_DEVICES_INPUTS).first {
            it.type == AudioDeviceInfo.TYPE_BUILTIN_MIC
        }
        val min = AudioRecord.getMinBufferSize(quality.sampleRate, MONO, encoding(quality))
        val record = AudioRecord.Builder()
            .setAudioSource(MediaRecorder.AudioSource.MIC)
            .setAudioFormat(format(MONO))
            .setBufferSizeInBytes(quality.bufferBytes(min, stereo = false))
            .build()
        val priority = Process.getThreadPriority(Process.myTid())
        try {
            check(record.state == AudioRecord.STATE_INITIALIZED && record.sampleRate == quality.sampleRate &&
                record.audioFormat == encoding(quality) && record.setPreferredDevice(route))
            // A vendor scheduler may deny the boost; recording can still work.
            runCatching { Process.setThreadPriority(Process.THREAD_PRIORITY_AUDIO) }
            record.startRecording()
            check(record.recordingState == AudioRecord.RECORDSTATE_RECORDING)
            Bridge.state.update { it.copy(micLive = it.mayRecord) }
            // Read a full block before committing the M header; a partial frame
            // must never eat the next heartbeat or STOP byte.
            val frame = ByteArray(1 + quality.micBytes).apply { this[0] = 'M'.code.toByte() }
            var offset = 1
            var last = SystemClock.elapsedRealtime()
            while (currentCoroutineContext().isActive && requested() && Bridge.state.value.mayRecord) {
                val bytes = record.read(frame, offset, frame.size - offset, AudioRecord.READ_NON_BLOCKING)
                check(bytes >= 0 && bytes % quality.bytesPerSample == 0)
                if (bytes == 0) {
                    check(SystemClock.elapsedRealtime() - last < 2500)
                    Thread.sleep(2)
                    continue
                }
                last = SystemClock.elapsedRealtime()
                offset += bytes
                if (offset == frame.size) {
                    currentCoroutineContext().ensureActive()
                    if (!requested() || !Bridge.state.value.mayRecord) break
                    send(frame)
                    meter(frame, 1, quality.micBytes)
                    offset = 1
                }
            }
        } finally {
            record.release()
            runCatching { Process.setThreadPriority(priority) }
            Bridge.state.update { it.copy(micLive = false) }
        }
    }

    private fun meter(data: ByteArray, start: Int, length: Int) {
        val level = (peak(data, start, length, quality.bytesPerSample) * 32768).toInt()
        highest.accumulateAndGet(level, ::maxOf)
    }

    fun sampleLevel() {
        val level = sqrt(highest.getAndSet(0) / 32768f)
        Bridge.level.value = maxOf(level, Bridge.level.value * 0.72f).let { if (it < 0.01f) 0f else it }
    }

    override fun close() = pauseOutput()

    private fun format(mask: Int) = AudioFormat.Builder().setEncoding(encoding(quality))
        .setSampleRate(quality.sampleRate).setChannelMask(mask).build()

    companion object {
        private const val STEREO = AudioFormat.CHANNEL_OUT_STEREO
        private const val MONO = AudioFormat.CHANNEL_IN_MONO

        // Display device classes only; no Bluetooth permission, addresses or saved device IDs.
        fun outputLabel(type: Int): String = when (type) {
            AudioDeviceInfo.TYPE_BUILTIN_SPEAKER, AudioDeviceInfo.TYPE_BUILTIN_SPEAKER_SAFE -> "手机扬声器"
            AudioDeviceInfo.TYPE_BUILTIN_EARPIECE -> "听筒"
            AudioDeviceInfo.TYPE_WIRED_HEADPHONES, AudioDeviceInfo.TYPE_WIRED_HEADSET -> "有线耳机"
            AudioDeviceInfo.TYPE_BLUETOOTH_A2DP, AudioDeviceInfo.TYPE_BLUETOOTH_SCO -> "蓝牙音频"
            AudioDeviceInfo.TYPE_BLE_HEADSET -> "蓝牙耳机"
            AudioDeviceInfo.TYPE_BLE_SPEAKER -> "蓝牙音箱"
            AudioDeviceInfo.TYPE_HEARING_AID -> "助听器"
            AudioDeviceInfo.TYPE_USB_HEADSET -> "USB 耳机"
            AudioDeviceInfo.TYPE_USB_DEVICE, AudioDeviceInfo.TYPE_USB_ACCESSORY -> "USB 音频"
            AudioDeviceInfo.TYPE_HDMI, AudioDeviceInfo.TYPE_HDMI_ARC, AudioDeviceInfo.TYPE_HDMI_EARC -> "HDMI"
            else -> "系统媒体设备"
        }

        private fun encoding(quality: AudioQuality): Int = when {
            quality.bitDepth == 16 -> AudioFormat.ENCODING_PCM_16BIT
            Build.VERSION.SDK_INT < 31 -> error("Extended integer PCM requires Android 12")
            quality.bitDepth == 24 -> AudioFormat.ENCODING_PCM_24BIT_PACKED
            else -> AudioFormat.ENCODING_PCM_32BIT
        }

        // Query the enabled directions only. Never create a recorder for this check.
        fun supports(quality: AudioQuality, speaker: Boolean, mic: Boolean): Boolean = runCatching {
            val pcm = encoding(quality)
            (!speaker || AudioTrack.getMinBufferSize(quality.sampleRate, STEREO, pcm) > 0) &&
                (!mic || AudioRecord.getMinBufferSize(quality.sampleRate, MONO, pcm) > 0)
        }.getOrDefault(false)
    }
}
