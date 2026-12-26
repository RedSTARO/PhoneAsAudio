package dev.redstar.phoneasaudio

import org.junit.Assert.*
import org.junit.Test

class PlaybackCalibrationTest {
    private val q = AudioQuality(192_000, 32)
    private val original = AudioTuning(prebufferMs = 5, playbackMs = 10, gameUsage = true, requests = 23,
        blockFrames = 0, pollMs = 2, micBlocks = 13, feedbackPpm = 333, recordMs = 26, queueMs = 160)

    private fun sample(p: PlaybackSettings, duration: Long, burst: Int = 20, fast: Boolean = false): PlaybackReading {
        val hz = q.sampleRate
        val frames = duration * hz / 1000
        val short = p.bufferMs < burst
        return PlaybackReading(duration, frames, if (short) frames/2 else frames, if (short) frames/2 else 0,
            if (short || p.startMs < burst) 30 else 0, p.startMs.toDouble(), 1.0, 0.0,
            p.startMs, p.bufferMs, fast, burst)
    }

    @Test fun measuredHalfSpeedOnShennongIsNeverAcceptedEvenIfVendorCountersAreMissing() {
        val originalReading = PlaybackReading(60_081, 11_529_850, 5_769_000, 5_760_471, 3004,
            162.0, 155.0, 0.0, 5, 10, false, 10)
        assertTrue(originalReading.steadyInput(q.sampleRate))
        assertFalse(originalReading.stable(q.sampleRate))
        assertFalse(originalReading.copy(underruns = 0, drops = 0, averageQueueMs = 0.0).stable(q.sampleRate))
        val tests = mutableListOf<PlaybackSettings>()
        val answer = PlaybackSearch(q, original).find { p,d ->
            tests.add(p)
            if (p == PlaybackSettings(original)) originalReading else sample(p,d)
        }!!
        assertEquals(PlaybackSettings(original), tests.first())
        assertTrue(tests.any { it.requestFast })
        assertFalse(answer.settings.requestFast)
        assertTrue(answer.settings.startMs in 20..22)
        assertTrue(answer.settings.bufferMs >= 40)
        assertTrue(answer.reading.durationMs >= 4500L)
        assertTrue(answer.settings in tests.takeLast(2))
        assertEquals(2, tests.count { it == answer.settings })
    }

    @Test fun rejectsIncompleteOrGrowingWindowsAndUsesOnlyCleanVerification() {
        val healthy = sample(PlaybackSettings(40,80,false),4500)
        assertTrue(healthy.stable(q.sampleRate))
        for (bad in listOf(healthy.copy(drops=1), healthy.copy(underruns=1), healthy.copy(played=0),
            healthy.copy(growthMs=35.0), healthy.copy(averageQueueMs=100.0), healthy.copy(input=0),
            healthy.copy(averagePendingMs=Double.NaN), healthy.copy(actualStartMs=0))) {
            assertFalse(bad.stable(q.sampleRate))
        }
        var confirms = 0
        val result = PlaybackSearch(q, original).find { p,d ->
            val reading = sample(p,d)
            if (d == PlaybackSearch.VERIFY_MS && ++confirms == 1) reading.copy(underruns=1) else reading
        }
        assertNotNull(result)
        assertEquals(2, confirms)
        assertNull(PlaybackSearch(q, original).find { p,d ->
            sample(p,d).let { if (d==PlaybackSearch.VERIFY_MS) it.copy(actualBufferMs=400) else it }
        })
    }

    @Test fun fastOnlyWinsIfMeasuredAndLowerPending() {
        val answer = PlaybackSearch(q, original).find { p,d -> sample(p,d,if (p.requestFast) 4 else 20,p.requestFast) }!!
        assertTrue(answer.settings.requestFast)
        assertEquals(5, answer.settings.startMs)
        val normal = PlaybackSearch(q, original).find { p,d ->
            val r = sample(p,d,if (p.requestFast) 4 else 20,p.requestFast)
            if (p.requestFast) r.copy(averagePendingMs=100.0) else r
        }!!
        assertFalse(normal.settings.requestFast)
    }

    @Test fun rechecksSecondCandidateInsteadOfTrustingOneLuckyOpening() {
        val checked = mutableListOf<PlaybackSettings>()
        val result = PlaybackSearch(q, original).find { p,d ->
            val reading = sample(p,d)
            if (d == PlaybackSearch.VERIFY_MS) checked.add(p)
            if (d == PlaybackSearch.VERIFY_MS && checked.size == 1) reading.copy(averagePendingMs=60.0) else reading
        }!!
        assertEquals(2,checked.size)
        assertEquals(checked[1],result.settings)
    }

    @Test fun boundedSearchHandlesLargeBurstsAllRatesAndNoResults() {
        val slow = PlaybackSearch(q, original).find { p,d -> sample(p,d,80) }!!
        assertTrue(slow.settings.startMs >= 80 && slow.settings.bufferMs >= 160)
        for (rate in AudioQuality.sampleRates) for (width in AudioQuality.bitDepths) {
            val format=AudioQuality(rate,width)
            var count=0
            assertNull(PlaybackSearch(format,original).find { p,_ ->
                assertNull(p.applyTo(original).error(format))
                count++
                null
            })
            assertTrue(count in 2..PlaybackSearch.MAX_TESTS)
        }
    }

    @Test fun measureMixerDeltaAndIgnoreOldQueueLoss() {
        val m = CalibrationMeter(q)
        for (i in 0..60) {
            val head = i*3840L
            m.observe(i*20L, head, head+3840, 192, head+6000, 50000L, 25)
        }
        val r = m.reading(3840,7680,false)!!
        assertTrue(r.stable(q.sampleRate))
        assertEquals(20, r.burstMs)
        assertEquals(0L, r.drops)
        assertEquals(0, r.underruns)
        assertEquals(21.0, r.averagePendingMs, 0.001)
        m.observe(1220, 0, 1000, 0, 240000, 50000, 25)
        assertNull(m.reading(3840,7680,false))
    }

    @Test fun calibrationTransitionsAreGuardedAndUndoPreservesRawCustomFields() {
        val state = BridgeState(quality=q,tuning=original)
        assertTrue(state.canCalibrate)
        assertFalse(state.copy(speaker=false).canCalibrate)
        assertFalse(state.copy(check=Check.RECOVERY).canCalibrate)
        val live=state.onEvent("UP")
        assertFalse(live.canCalibrate)
        assertTrue(live.withPlaybackInfo("playing").canCalibrate)
        for (base in listOf(state,live)) {
            val run = CalibrationStatus(true,base.phase==Phase.IDLE,"","",token=125)
            val active = base.copy(calibration=run)
            val result = run.copy(running=false,success=true,token=0)
            val next = PlaybackSettings(22,45,true)
            assertFalse(active.canStart || active.canCalibrate || active.canChangeQuality || active.canUndoCalibration)
            assertEquals(active,active.completeCalibration(100,next,result))
            assertEquals(active,active.completeCalibration(125,next.copy(bufferMs=10),result))
            for (cancelled in listOf(active.copy(calibration=run.copy(cancelling=true)),
                active.interruptCalibration("cancel"),active.onEvent("SLEEP"),active.onEvent("UNPLUGGED"),active.finished(null))) {
                assertEquals(cancelled,cancelled.completeCalibration(125,next,result))
            }
            val applied = active.completeCalibration(125,next,result)
            assertTrue(applied.canUndoCalibration)
            assertEquals(q,applied.quality)
            assertEquals(original.copy(prebufferMs=22,playbackMs=45,lowLatency=true),applied.tuning)
            val restored = applied.undoCalibration()
            assertEquals(original,restored.tuning)
            assertFalse(restored.canUndoCalibration)
            assertFalse(applied.finished(null).withQuality(q,original.copy(queueMs=78)).canUndoCalibration)
        }
    }

    @Test fun trialBoundaryClearsOldAudioButPreservesMonotonicCounters() {
        val fifo=PlaybackQueue(q,480)
        val bytes=ByteArray(480*q.stereoFrameBytes) { 10 }
        repeat(3) { fifo.offer(bytes,bytes.size) }
        fifo.discardPending()
        assertEquals(0,fifo.take(bytes,0))
        assertEquals(960L,fifo.discardedFrames)
        assertEquals(1440L,fifo.receivedFrames)
        fifo.offer(byteArrayOf(0,0,0,0,0,0,0,0),8)
        assertEquals(8,fifo.take(bytes,0))
        assertEquals(1441L,fifo.receivedFrames)
        assertEquals(0,bytes.first().toInt())
    }
}
