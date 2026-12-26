package dev.redstar.phoneasaudio

import kotlin.math.abs
import kotlin.math.roundToInt

internal data class FrameArrival(val position: Long, val nanoTime: Long)

/** One short, uninterrupted AudioTrack verification. Both ends use CLOCK_MONOTONIC.
 * Project the track timestamp to the newest received frame, in track-rate units.
 * That distance already includes the app queue and track; do not add either again. */
internal class PresentationLatency(private val rate: Int) {
    private val estimates = mutableListOf<Double>()
    private var previousPosition = 0L
    private var previousTime = 0L

    fun observe(arrival: FrameArrival, written: Long, position: Long, timestampNs: Long, nowNs: Long) {
        // getTimestamp may fail, repeat, lag, or refer to a future committed frame.
        // These tracks run for only seconds, so neither frame counter should wrap.
        if (arrival.nanoTime <= 0 || arrival.nanoTime > nowNs || nowNs - arrival.nanoTime > 200_000_000L ||
            timestampNs <= 0 || timestampNs - nowNs !in -500_000_000L..1_000_000_000L ||
            position !in 1..written || arrival.position < written || arrival.position - position > rate * 3L ||
            timestampNs <= previousTime || position <= previousPosition) return

        val elapsedNs = timestampNs - previousTime
        val advanced = position - previousPosition
        val first = previousTime == 0L
        previousPosition = position
        previousTime = timestampNs
        // Don't trust a timestamp until the route's clock actually advances at
        // the stream sample rate. Ignore unstable anchors without failing calibration.
        if (first || elapsedNs < 100_000_000L || abs(advanced * 1e9 / elapsedNs / rate - 1) > 0.08) return

        val ms = (timestampNs - arrival.nanoTime) / 1e6 + (arrival.position - position) * 1000.0 / rate
        if (ms in 0.5..3000.0) estimates.add(ms)
    }

    fun medianMs(): Int? {
        if (estimates.size < 3) return null
        val values = estimates.sorted()
        val middle = values.size / 2
        return ((values[middle] + values[(values.size - 1) / 2]) / 2).roundToInt()
    }
}
