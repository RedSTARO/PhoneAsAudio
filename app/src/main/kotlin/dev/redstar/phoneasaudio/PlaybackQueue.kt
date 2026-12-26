package dev.redstar.phoneasaudio

import java.util.concurrent.TimeUnit
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

/** Single reader/writer FIFO. Never wait for the speaker from the USB packet reader. */
internal class PlaybackQueue(
    private val quality: AudioQuality,
    queueFrames: Int = quality.framesForMs(AudioTuning.Default.queueMs),
) {
    // This is a ceiling, not a startup delay. A 40 ms mixer can stall the writer
    // for much longer than a single USB block, especially on route changes.
    private val ring = ByteArray(queueFrames * quality.stereoFrameBytes)
    private val lock = ReentrantLock()
    private val available = lock.newCondition()
    private var head = 0
    private var size = 0
    @Volatile var stopped = false
        private set
    @Volatile var discardedFrames = 0L
        private set
    @Volatile var receivedFrames = 0L
        private set
    val queuedFrames get() = lock.withLock { size / quality.stereoFrameBytes }
    private var lastArrivalNs = 0L

    /** Only the single consumer calls this, immediately after completely writing
     * a block. Pair the newest frame boundary and its arrival under one lock. */
    fun latestArrival(written: Long): FrameArrival = lock.withLock {
        FrameArrival(written + size / quality.stereoFrameBytes, lastArrivalNs)
    }

    fun offer(data: ByteArray, bytes: Int) = lock.withLock {
        require(bytes in 1..minOf(data.size, ring.size) && bytes % quality.stereoFrameBytes == 0)
        if (stopped) return@withLock
        // Only a prolonged stall can fill the entire FIFO. Keep latency bounded
        // in that case, dropping only whole stereo frames, never sample bytes.
        val excess = size + bytes - ring.size
        if (excess > 0) {
            head = (head + excess) % ring.size
            size -= excess
            discardedFrames += excess / quality.stereoFrameBytes
        }
        val tail = (head + size) % ring.size
        val first = minOf(bytes, ring.size - tail)
        data.copyInto(ring, tail, 0, first)
        if (bytes > first) data.copyInto(ring, 0, first, bytes)
        size += bytes
        receivedFrames += bytes / quality.stereoFrameBytes
        lastArrivalNs = System.nanoTime()
        available.signal()
    }

    /** -1 on close, 0 on timeout. Never hold the lock across an AudioTrack call. */
    fun take(output: ByteArray, waitMs: Long): Int = lock.withLock {
        require(output.isNotEmpty() && output.size % quality.stereoFrameBytes == 0)
        var remaining = TimeUnit.MILLISECONDS.toNanos(waitMs)
        while (!stopped && size == 0 && remaining > 0) remaining = available.awaitNanos(remaining)
        if (stopped) return@withLock -1
        val bytes = minOf(size, output.size)
        val first = minOf(bytes, ring.size - head)
        ring.copyInto(output, 0, head, head + first)
        if (bytes > first) ring.copyInto(output, first, 0, bytes - first)
        head = (head + bytes) % ring.size
        size -= bytes
        bytes
    }

    /** Discard stale audio between muted calibration tracks. Never reset the
     * overflow counters: trial windows and the session monitor use deltas. */
    fun discardPending() = lock.withLock {
        size = 0
        head = 0
        lastArrivalNs = 0L
    }

    fun stop() = lock.withLock {
        stopped = true
        size = 0
        available.signalAll()
    }
}

/** Monitor how much audio the media mixer has yet to take. Average over many
 * mixer periods: a single sample can vary by 40 ms on deep-buffer outputs.
 * Only steer the gadget's optional asynchronous feedback, never the Android
 * device rate, audio samples or the selected USB format. */
internal class PlaybackClock(
    private val rate: Int,
    prebufferMs: Int = AudioTuning.Default.prebufferMs,
    private val enabled: Boolean = true,
) {
    // The old fixed 65..115 ms window would drive a 20 ms track to overfill.
    // Adapt the deadband to the actual start threshold selected by Android.
    private val lowMs = maxOf(1, prebufferMs * 65 / 100)
    private val highMs = prebufferMs + maxOf(2, prebufferMs * 15 / 100)
    private var total = 0L
    private var count = 0
    var meanMs = 0
        private set
    var command = 'K'
        private set

    fun observe(written: Long, head: Int, capacity: Int, queued: Int) {
        // Playback head is an unsigned, wrapping 32-bit counter. During a
        // reroute some devices reset it; don't act on impossible measurements.
        val ready = written.toInt() - head
        if (ready !in 0..capacity) {
            reset()
            return
        }
        total += ready + queued
        if (++count < 40) return
        meanMs = (total * 1000 / (rate * count)).toInt()
        total = 0L
        count = 0
        command = when {
            !enabled -> 'K'
            meanMs < lowMs -> '+'
            meanMs > highMs -> '-'
            else -> 'K'
        }
    }

    fun reset() {
        total = 0L
        count = 0
        meanMs = 0
        command = 'K'
    }
}

/** Keep the current block across partial and zero-length writes, including
 * while priming a new AudioTrack. The USB reader runs on a different thread. */
internal class PlaybackWriter(private val frameBytes: Int, private val primeFrames: Int) {
    private var filled = 0
    var started = false
        private set

    fun write(
        bytes: Int, send: (offset: Int, remaining: Int) -> Int, start: () -> Unit,
        stopped: () -> Boolean, waitForSpace: () -> Unit,
    ) {
        var position = 0
        while (position < bytes && !stopped()) {
            // A large USB block must not force the user to accept a larger
            // start threshold. Start exactly on the selected whole frame.
            val remaining = if (started) bytes - position
                else minOf(bytes - position, (primeFrames - filled) * frameBytes)
            val count = send(position, remaining)
            check(count in 0..remaining && count % frameBytes == 0)
            position += count
            if (!started) {
                filled += count / frameBytes
                if (filled >= primeFrames || count == 0) {
                    start()
                    started = true
                }
            }
            if (count == 0) waitForSpace()
        }
    }
}
