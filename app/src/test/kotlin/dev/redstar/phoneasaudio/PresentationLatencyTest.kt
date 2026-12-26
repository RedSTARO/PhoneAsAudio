package dev.redstar.phoneasaudio

import org.junit.Assert.*
import org.junit.Test

class PresentationLatencyTest {
    private val origin = 42_000_000_000L

    @Test fun queueAndTrackAreIncludedOnceAtEveryRate() {
        for (hz in AudioQuality.sampleRates) {
            val meter = PresentationLatency(hz)
            repeat(6) { i ->
                val t = origin + i * 500_000_000L
                val rendered = hz.toLong() + i * hz / 2
                val written = rendered + hz * 30 / 1000
                val newest = written + hz * 20 / 1000
                // 20 ms queue + 30 ms from timestamped frame to written edge,
                // timestamp 7 ms old; sample the arrival 2 ms after it occurred.
                meter.observe(FrameArrival(newest, t - 2_000_000), written, rendered, t - 7_000_000, t)
            }
            assertEquals(45, meter.medianMs())
        }
    }

    @Test fun usesMedianAndAcceptsFutureCommittedPresentationTimes() {
        val meter = PresentationLatency(48_000)
        for ((i,ms) in listOf(30L,30L,32L,280L,29L,31L).withIndex()) {
            val pos = 24_000L * (i + 1)
            val time = origin + i * 500_000_000L
            meter.observe(FrameArrival(pos + 48 * (ms - 10), time), pos, pos, time + 10_000_000, time)
        }
        assertEquals(31, meter.medianMs())
    }

    @Test fun missingFrozenStaleOrInvalidTimesDoNotBecomeAResult() {
        val meter = PresentationLatency(48_000)
        assertNull(meter.medianMs())
        repeat(10) { i ->
            val t = origin + i * 500_000_000L
            val pos = (i+1) * 24_000L
            val arrival = FrameArrival(pos + 480, t)
            meter.observe(arrival, pos, pos, 0, t)
            meter.observe(arrival, pos, pos, t - 900_000_000, t)
            meter.observe(arrival, pos, pos + 1, t, t)
            meter.observe(arrival, pos, 24_000L, origin, t)
            meter.observe(FrameArrival(pos, 0), pos, pos, t, t)
        }
        assertNull(meter.medianMs())
        val wrongRate = PresentationLatency(192_000)
        repeat(9) { i ->
            val t = origin + i * 500_000_000L
            val pos = (i + 1) * 24_000L
            wrongRate.observe(FrameArrival(pos + 1920, t), pos, pos, t, t)
        }
        assertNull(wrongRate.medianMs())
    }

    @Test fun queueTracksTheSameBoundaryAcrossPartialReadsAndTrialResets() {
        val q = AudioQuality(44_100, 24)
        val queue = PlaybackQueue(q, 100)
        queue.offer(ByteArray(60 * 6), 60 * 6)
        val initial = queue.latestArrival(0)
        assertEquals(60L, initial.position)
        assertTrue(initial.nanoTime > 0)
        assertEquals(18, queue.take(ByteArray(18), 0))
        assertEquals(initial, queue.latestArrival(3))
        queue.offer(ByteArray(50 * 6), 50 * 6)
        assertEquals(103L, queue.latestArrival(3).position)
        queue.discardPending()
        assertEquals(FrameArrival(0, 0), queue.latestArrival(0))
    }

    @Test fun reportUsesTheWinningVerificationNotTheLastTrial() {
        val q = AudioQuality(48_000, 16)
        val tested = mutableListOf<PlaybackSettings>()
        val winner = PlaybackSearch(q, AudioTuning.Default).find { p, duration ->
            val verified = duration == PlaybackSearch.VERIFY_MS
            if (verified) tested.add(p)
            PlaybackReading(duration, duration * 48, duration * 48, 0, 0,
                p.startMs.toDouble(), 0.0, 0.0, p.startMs, p.bufferMs, false, 20,
                if (verified) 30 + tested.size else null)
        }!!
        assertEquals(2, tested.size)
        assertEquals(tested.first(), winner.settings)
        assertEquals(31, winner.reading.totalLatencyMs)
        val report = CalibrationStatus(false, true, "完成", "", success = true, totalLatencyMs = 31)
        assertNull(report.interrupted("中断").totalLatencyMs)
    }
}
