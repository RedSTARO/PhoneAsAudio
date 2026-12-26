package dev.redstar.phoneasaudio

import kotlin.math.abs
import kotlin.math.roundToInt

/** Only these fields can be changed without renegotiating the stream. In particular
 * never turn an automatic USB parameter into a fixed one when saving a result. */
data class PlaybackSettings(val startMs: Int, val bufferMs: Int, val requestFast: Boolean) {
    constructor(t: AudioTuning) : this(t.prebufferMs, t.playbackMs, t.lowLatency)

    fun applyTo(t: AudioTuning) = t.copy(prebufferMs = startMs, playbackMs = bufferMs, lowLatency = requestFast)
}

data class CalibrationStatus(
    val running: Boolean, val local: Boolean, val title: String, val detail: String,
    val progress: Float = 0f, val success: Boolean = false,
    internal val token: Long = 0, internal val cancelling: Boolean = false,
    val totalLatencyMs: Int? = null,
) {
    fun interrupted(reason: String) = CalibrationStatus(false, local, reason, "未更改原参数。")
}

/** A window of deltas from ONE track. Frames include silence: requiring signal
 * energy would falsely reject a continuous stream containing pauses in the music. */
internal data class PlaybackReading(
    val durationMs: Long, val input: Long, val played: Long, val drops: Long, val underruns: Int,
    val averagePendingMs: Double, val averageQueueMs: Double, val growthMs: Double,
    val actualStartMs: Int, val actualBufferMs: Int, val fast: Boolean, val burstMs: Int,
    val totalLatencyMs: Int? = null,
) {
    fun steadyInput(rate: Int): Boolean = durationMs >= 1000 &&
        abs(input * 1000.0 / (durationMs * rate) - 1.0) <= 0.025

    fun stable(rate: Int): Boolean {
        if (!steadyInput(rate) || drops != 0L || underruns != 0 || actualStartMs <= 0 ||
            actualBufferMs < actualStartMs || averagePendingMs !in 0.0..1500.0) return false
        // Either head can straddle a mixer burst at the window boundary. Compare
        // rates as well as hardware counters (some HALs never report underruns).
        val tolerance = if (durationMs >= 4000) 0.02 else 0.055
        return abs(played * 1000.0 / (durationMs * rate) - 1.0) <= tolerance &&
            growthMs <= maxOf(6.0, burstMs * 0.6) && averageQueueMs <= maxOf(12.0, burstMs * 1.5)
    }
}

internal data class Trial(val settings: PlaybackSettings, val reading: PlaybackReading)

/** One set of counters per newly opened track. The writer can sleep across an
 * entire burst; integrate over time rather than weighting by write frequency. */
internal class CalibrationMeter(private val quality: AudioQuality) {
    private var first = -1L
    private var firstHead = 0L
    private var firstInput = 0L
    private var firstDrops = 0L
    private var firstUnderruns = 0
    private var last = 0L
    private var head = 0L
    private var input = 0L
    private var drops = 0L
    private var underruns = 0
    private val steps = IntArray(101)
    private var count = 0
    private var pendingTime = 0.0
    private var queueTime = 0.0
    private var initialPending = 0.0
    private var recentPending = 0.0
    private var recentWeight = 0.0
    private var invalid = false

    val elapsed get() = if (first < 0) 0L else last - first

    fun observe(now: Long, played: Long, written: Long, queued: Int, received: Long, discarded: Long, xruns: Int) {
        if (first < 0) {
            first = now
            firstHead = played
            firstInput = received
            firstDrops = discarded
            firstUnderruns = xruns
        } else {
            val dt = now - last
            if (dt !in 1..180 || played < head || received < input || discarded < drops || xruns < underruns) invalid = true
            if (played > head) {
                val step = quality.msForFrames((played - head).coerceAtMost(quality.sampleRate.toLong()).toInt())
                steps[step.coerceIn(1, 100)]++
                count++
            }
            val pending = (written - played + queued) * 1000.0 / quality.sampleRate
            pendingTime += dt * pending
            queueTime += dt * queued * 1000.0 / quality.sampleRate
            // Compare the first 300 ms with an exponentially smoothed tail.
            if (last - first < 300) initialPending += minOf(dt, 300 - (last - first)) * pending
            val decay = 1.0 - dt.coerceIn(0, 180) / 220.0
            recentPending = recentPending * decay + dt * pending
            recentWeight = recentWeight * decay + dt
        }
        if (played > written) invalid = true
        head = played
        input = received
        drops = discarded
        underruns = xruns
        last = now
    }

    fun reading(startFrames: Int, bufferFrames: Int, fast: Boolean): PlaybackReading? {
        if (invalid || elapsed < 1000 || count < 5 || recentWeight <= 0) return null
        var middle = (count + 1) / 2
        val burst = steps.indices.first { middle -= steps[it]; middle <= 0 }
        return PlaybackReading(elapsed, input - firstInput, head - firstHead, drops - firstDrops,
            underruns - firstUnderruns, pendingTime / elapsed, queueTime / elapsed,
            recentPending / recentWeight - initialPending / 300, quality.msForFrames(startFrames),
            quality.msForFrames(bufferFrames), fast, burst)
    }
}

/** Measures the current output, brackets a stable starting fill, then refines
 * that boundary. Capacity and start threshold are NOT equivalent: the former
 * must accommodate a whole mixer request even when aiming for a short fill. */
internal class PlaybackSearch(private val quality: AudioQuality, tuning: AudioTuning) {
    private val original = PlaybackSettings(tuning)
    private val blockMs = quality.msForFrames(tuning.effective(quality).blockFrames).coerceAtLeast(1)

    companion object {
        const val TEST_MS = 1200L
        const val VERIFY_MS = 4500L
        const val MAX_TESTS = 11
    }

    fun find(measure: (PlaybackSettings, Long) -> PlaybackReading?): Trial? {
        val tried = linkedMapOf<PlaybackSettings, PlaybackReading?>()
        val stable = mutableListOf<Trial>()
        fun test(p: PlaybackSettings): PlaybackReading? {
            if (p in tried) return tried[p]
            if (tried.size >= MAX_TESTS) return null
            val r = measure(p, TEST_MS)
            tried[p] = r
            if (r != null && r.stable(quality.sampleRate) && (!p.requestFast || r.fast)) stable.add(Trial(p,r))
            return r
        }

        val baseline = test(original)
        // Start from measured mixer geometry, not the hardware HAL's often
        // smaller frames-per-buffer property. Probe both Android paths; a denied
        // FAST hint doesn't count as a separate successful path.
        val paths = mutableListOf<Pair<Boolean, Int>>()
        for (fast in listOf(false, true)) {
            // A large current buffer can cause FAST to be rejected. Probe
            // again at a smaller capacity before ruling out that path.
            var burst = if (fast == original.requestFast) baseline?.burstMs ?: 0 else 0
            val start = maxOf(24, burst + 2 * blockMs, 3 * blockMs).coerceAtMost(150)
            val trial = if (fast) test(PlaybackSettings(maxOf(6, blockMs), maxOf(16, 3 * blockMs), true))
                else test(PlaybackSettings(start, maxOf(2 * start, 48), false))
            if (fast && trial?.fast != true && !(original.requestFast && baseline?.fast == true)) continue
            burst = maxOf(burst, trial?.burstMs ?: 0, blockMs).coerceIn(2, 100)
            paths.add(fast to burst)
        }

        for ((fast, burst) in paths.sortedByDescending { it.first }) {
            // Grow until the first clean window. Then try smaller fills. Keep
            // at least two observed bursts of capacity; don't force it to fill.
            fun at(ms: Int) = PlaybackSettings(ms, maxOf(10, 2 * burst, ms + burst + blockMs), fast)
            // A small initial fill may be stable even if a larger one leaves
            // excessive queued data. Test it independently of the upper bound.
            test(at(5))
            test(at((burst + blockMs).coerceIn(6, 150)))
            var hi = stable.filter { it.settings.requestFast == fast }.minOfOrNull { it.settings.startMs }
            var attempt = maxOf(2 * burst + blockMs, 48)
            while (hi == null && tried.size < MAX_TESTS) {
                val candidate = at(attempt)
                test(candidate)
                if (stable.any { it.settings == candidate }) hi = attempt
                else if (attempt >= 300) break
                else attempt = minOf(300, attempt * 2)
            }
            var good = hi ?: continue
            var bad = 4
            val steps = if (paths.size == 1) 5 else 3
            for (i in 0 until steps) {
                if (tried.size >= MAX_TESTS || good - bad <= 1) break
                val target = if (i == 0) 5 else (bad + good) / 2
                val candidate = at(target)
                test(candidate)
                if (stable.any { it.settings == candidate }) good = target else bad = target
            }
        }

        // Prefer the lowest measured pending audio, not the smallest requested
        // buffer. Break near-ties by actual startup delay then available headroom.
        val ranked = stable.sortedWith(compareBy<Trial> { it.reading.averagePendingMs.roundToInt() }
            .thenBy { it.reading.actualStartMs }.thenByDescending { it.reading.actualBufferMs })
        // Track startup can change the amount of queued audio by a whole burst.
        // Reopen the best two contenders and minimize their worst observed fill.
        // If both fail, give the next clean candidate one last verification.
        val verified = mutableListOf<Pair<Trial, Double>>()
        for ((i, candidate) in ranked.take(3).withIndex()) {
            if (i == 2 && verified.isNotEmpty()) break
            val r = measure(candidate.settings, VERIFY_MS) ?: continue
            if (r.durationMs >= VERIFY_MS && r.stable(quality.sampleRate) && r.fast == candidate.reading.fast &&
                r.actualBufferMs == candidate.reading.actualBufferMs && r.actualStartMs == candidate.reading.actualStartMs) {
                verified.add(Trial(candidate.settings, r) to maxOf(candidate.reading.averagePendingMs, r.averagePendingMs))
            }
        }
        return verified.minByOrNull { it.second }?.first
    }
}
