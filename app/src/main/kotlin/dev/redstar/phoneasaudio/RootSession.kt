package dev.redstar.phoneasaudio

import android.content.Context
import android.os.SystemClock
import android.util.Log
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

/** One su process per operation, with an explicit app acknowledgement before any USB change. */
internal class RootSession(
    private val context: Context,
    private val mode: String,
    private val quality: AudioQuality = AudioQuality.Default,
    private val tuning: AudioTuning = AudioTuning.Default,
) {
    @Volatile private var acknowledged = false
    @Volatile private var lastPacket = 0L
    private val failure = AtomicReference<String?>(null)
    private val micRequested = MutableStateFlow(false)
    private val stopping get() = Bridge.state.value.phase == Phase.STOPPING || failure.get() != null

    suspend fun run(): String? = withContext(Dispatchers.IO) {
        val file = File(context.applicationInfo.nativeLibraryDir, "libphoneaudio.so")
        if (!file.isFile || !file.canExecute()) return@withContext "HELPER"
        require(mode in setOf("probe", "restore", "duplex", "speaker", "mic"))
        // Recovery is independent of all stored preferences, even if invalid.
        val inspect = mode == "probe" || mode == "restore"
        val config = if (inspect) AudioSessionConfig(AudioQuality.Default, AudioTuning.Default)
            else AudioSessionConfig(quality, tuning)
        val operation = if (inspect) mode else {
            if (!PhoneAudio.supports(quality, mode != "mic", mode != "speaker")) return@withContext "QUALITY"
            "$mode ${config.helperArguments}"
        }
        val executable = file.absolutePath.replace("'", "'\\''")
        val process = try {
            ProcessBuilder("su", "-c", "exec '$executable' $operation").start()
        } catch (_: Exception) {
            return@withContext "ROOT"
        }
        try {
            transact(process, config)
        } finally {
            withContext(NonCancellable) {
                // EOF also instructs the helper to stop and roll back. Never
                // force-kill a running USB helper just to close a UI window.
                runCatching { process.outputStream.close() }
                if (!process.waitFor(2, TimeUnit.SECONDS)) process.destroy()
                process.inputStream.close()
                process.errorStream.close()
            }
        }
    }

    private suspend fun transact(process: Process, config: AudioSessionConfig): String? = coroutineScope {
        val audio = PhoneAudio(context, config) { if (!stopping) failure.compareAndSet(null, "TRACK") }
        val pipe = process.outputStream
        fun write(packet: ByteArray) = synchronized(pipe) {
            pipe.write(packet)
            pipe.flush()
        }
        val keepAlive = byteArrayOf('K'.code.toByte())
        val quit = byteArrayOf('Q'.code.toByte())
        lastPacket = SystemClock.elapsedRealtime()
        val monitor = launch {
            var stopAt = 0L
            while (isActive) {
                delay(60)
                audio.sampleLevel()
                val now = SystemClock.elapsedRealtime()
                if (!acknowledged && now - lastPacket > 45_000) failure.compareAndSet(null, "AUTH_TIMEOUT")
                if (acknowledged && now - lastPacket > 10_000) failure.compareAndSet(null, "UNCERTAIN")
                if (stopping && stopAt == 0L) {
                    stopAt = now
                    micRequested.value = false
                    if (!acknowledged) process.destroy() else runCatching { write(quit) }
                }
                if (stopAt > 0 && now - stopAt > 5_000) {
                    if (acknowledged) failure.set("UNCERTAIN")
                    process.destroy()
                    break
                }
            }
        }
        val diagnostics = launch {
            runCatching {
                process.errorStream.bufferedReader().useLines { lines ->
                    lines.forEach {
                        if (it.startsWith("USB OUT:")) Log.i("PhoneAsAudio", it.take(250))
                        else {
                            Log.w("PhoneAsAudio", it.take(250))
                            if (!stopping) Bridge.state.update { state -> state.withTransportNotice(it) }
                        }
                    }
                }
            }
        }
        val microphone = launch {
            combine(micRequested, Bridge.state) { requested, state -> requested && state.mayRecord }
                .distinctUntilChanged().collectLatest { capture ->
                    if (capture && !stopping) {
                        try {
                            // Keep the blocking capture loop off the flow collector.
                            withContext(Dispatchers.IO.limitedParallelism(1)) {
                                audio.record({ micRequested.value && !stopping }) { write(it) }
                            }
                        } catch (e: CancellationException) {
                            throw e
                        } catch (_: Exception) {
                            if (!stopping) failure.compareAndSet(null, "RECORD")
                        }
                    }
                }
        }
        try {
            val result = PacketReader(process.inputStream, config).read(
                onAudio = { bytes, count ->
                    if (!stopping) {
                        try { audio.play(bytes, count) }
                        catch (_: Exception) { failure.compareAndSet(null, "TRACK") }
                    }
                },
                onEvent = { event ->
                    lastPacket = SystemClock.elapsedRealtime()
                    when (event) {
                        "ROOT" -> {
                            acknowledged = true
                            write(if (stopping) quit else keepAlive)
                            Bridge.state.update { it.onEvent(event) }
                        }
                        "ALIVE" -> if (!stopping) write(byteArrayOf(audio.feedback.code.toByte()))
                        "MIC_ON" -> micRequested.value = !stopping
                        "MIC_OFF" -> micRequested.value = false
                        else -> {
                            if (event in setOf("WAIT", "SLEEP", "UNPLUGGED")) {
                                micRequested.value = false
                                audio.pauseOutput()
                            }
                            Bridge.state.update { it.onEvent(event) }
                        }
                    }
                },
            )
            when {
                result == "RESTORE" -> result
                stopping && result == "PIPE" -> failure.get()
                else -> failure.get() ?: result
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.w("PhoneAsAudio", "Audio helper stopped before a final status packet", e)
            when {
                acknowledged -> "UNCERTAIN"
                stopping -> failure.get()
                else -> "ROOT"
            }
        } finally {
            withContext(NonCancellable) {
                monitor.cancel()
                micRequested.value = false
                microphone.cancelAndJoin()
                audio.close()
                runCatching { pipe.close() }
                diagnostics.cancel()
                if (process.isAlive && !process.waitFor(2, TimeUnit.SECONDS)) process.destroy()
            }
        }
    }
}
