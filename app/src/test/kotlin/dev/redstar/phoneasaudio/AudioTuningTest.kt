package dev.redstar.phoneasaudio

import org.junit.Assert.*
import org.junit.Test

class AudioTuningTest {
    private val q = AudioQuality(48_000, 24)
    private val custom = AudioTuning(
        prebufferMs = 21, playbackMs = 49, queueMs = 63, recordMs = 33,
        lowLatency = true, gameUsage = false, blockFrames = 96,
        capturePeriods = 7, playbackPeriods = 5, requests = 25, pollMs = 3,
        micBlocks = 12, feedbackPpm = 317,
    )

    @Test fun upgradePreservesOriginalDeviceAndProtocolGeometry() {
        for (rate in AudioQuality.sampleRates) for (bits in AudioQuality.bitDepths) {
            val quality = AudioQuality(rate, bits)
            val stored = AudioTuning.fromSettings(mapOf("sampleRate" to rate, "bitDepth" to bits), quality)
            assertEquals(AudioTuning.Default, stored)
            val session = AudioSessionConfig(quality, stored)
            assertEquals(quality.micBytes, session.micBytes)
            assertEquals(quality.stereoBytes, session.stereoBytes)
            assertEquals(rate / 10, session.prebufferFrames)
            assertEquals(rate * 14 / 100, session.playbackFrames)
            assertEquals(rate * 16 / 100, session.queueFrames)
            val expected = if (rate > 96_000) "16 16 32 2" else "8 8 16 3"
            assertEquals("$rate $bits ${quality.blockFrames} $expected 4 500", session.helperArguments)
        }
    }

    @Test fun settingsRoundTripAndIndependentFlags() {
        val session = AudioSessionConfig(q, custom)
        assertEquals("48000 24 96 7 5 25 3 12 317", session.helperArguments)
        assertEquals(288, session.micBytes)
        assertEquals(576, session.stereoBytes)
        assertEquals(1008, session.prebufferFrames)
        assertEquals(2352, session.playbackFrames)
        assertEquals(3024, session.queueFrames)
        assertEquals(49 * 48 * 6, q.bufferBytes(4, true, custom))
        assertEquals(33 * 48 * 3, q.bufferBytes(4, false, custom))
        assertEquals(30_006, q.bufferBytes(30_001, true, custom))
        for (game in listOf(false, true)) for (low in listOf(false, true)) {
            val selected = custom.copy(gameUsage = game, lowLatency = low)
            val restored = AudioTuning.fromSettings(selected.asSettings(), q)
            assertEquals(selected, restored)
            assertEquals(session.helperArguments, AudioSessionConfig(q, restored).helperArguments)
        }
        val auto = AudioTuning.Default.copy(prebufferMs = 60, feedbackPpm = 0)
        assertEquals(auto, AudioTuning.fromSettings(auto.asSettings(), q))
        assertEquals(0, auto.effective(q).feedbackPpm)
        assertEquals(0, auto.blockFrames)
        assertEquals(240, auto.effective(q).blockFrames)
    }

    @Test fun showNegotiatedBuffersAndReportRejectedLatencyHint() {
        val config = AudioSessionConfig(q, custom)
        val actual = config.playbackInfo(1200, 3840, false, 7, 333L)
        assertTrue(actual.contains("起播 25 ms") && actual.contains("播放缓冲 80 ms"))
        assertTrue(actual.contains("系统未启用低延迟"))
        assertTrue(actual.contains("欠载 7 次") && actual.contains("丢弃 333 帧"))
        assertEquals("起播 21 ms · 播放缓冲 49 ms · 低延迟已启用",
            config.playbackInfo(1008, 2352, true, 0, 0))
        val normal = AudioSessionConfig(q, custom.copy(lowLatency = false))
        assertFalse(normal.playbackInfo(1008, 2352, false, 0, 0).contains("低延迟"))
    }

    @Test fun enforceRangesBeforeSavingOrStarting() {
        val state = BridgeState(quality = q, tuning = custom)
        val invalid = listOf(
            custom.copy(prebufferMs = 4), custom.copy(prebufferMs = 301, playbackMs = 500),
            custom.copy(prebufferMs = 50), custom.copy(playbackMs = 9, prebufferMs = 5),
            custom.copy(playbackMs = 501), custom.copy(queueMs = 9), custom.copy(queueMs = 501),
            custom.copy(recordMs = 4), custom.copy(recordMs = 301), custom.copy(blockFrames = -1),
            custom.copy(blockFrames = 47), custom.copy(blockFrames = 481), custom.copy(capturePeriods = 3),
            custom.copy(capturePeriods = 17), custom.copy(playbackPeriods = 1), custom.copy(playbackPeriods = 17),
            custom.copy(requests = 1), custom.copy(requests = 65), custom.copy(pollMs = 6),
            custom.copy(pollMs = -1), custom.copy(micBlocks = 1), custom.copy(micBlocks = 33),
            custom.copy(feedbackPpm = -1), custom.copy(feedbackPpm = 1001),
        )
        for (draft in invalid) {
            assertNotNull(draft.error(q))
            assertThrows(IllegalArgumentException::class.java) { AudioSessionConfig(q, draft) }
            assertFalse(state.copy(tuning = draft).canStart)
            assertEquals(state, state.withQuality(q, draft))
        }
        val migrated = AudioTuning.fromSettings(custom.asSettings() + mapOf(
            "queueMs" to "oops", "requests" to Int.MAX_VALUE, "recordMs" to -1,
        ), q)
        assertEquals(custom.copy(queueMs = 160, requests = 0, recordMs = 40), migrated)
        assertEquals(state, state.withQuality(AudioQuality(192_000, 24), custom))
    }

    @Test fun geometryIsSafeForEveryRateAndWholeFrameWidth() {
        for (rate in AudioQuality.sampleRates) for (bits in AudioQuality.bitDepths) {
            val quality = AudioQuality(rate, bits)
            val shortest = (rate + 999) / 1000
            val longest = minOf(480, rate / 100)
            assertNotNull(custom.copy(blockFrames = shortest - 1).error(quality))
            assertNotNull(custom.copy(blockFrames = longest + 1).error(quality))
            for (block in listOf(shortest, longest)) for (periods in 4..16) {
                val opts = AudioTuning(blockFrames = block, capturePeriods = periods, playbackPeriods = periods,
                    queueMs = 10, requests = 64, micBlocks = 32, feedbackPpm = 1000)
                val session = AudioSessionConfig(quality, opts)
                assertTrue(session.stereoBytes + 5 <= 4096)
                assertTrue(session.queueFrames >= block)
                assertTrue(session.stereoBytes * periods <= 65536)
                assertTrue(session.tuning.pollMs * 2 * rate <= 1000 * block * periods)
                assertTrue(session.helperArguments.matches(Regex("[0-9]+( [0-9]+){8}")))
                assertNotNull(opts.copy(pollMs = opts.maxPollMs(quality) + 1).error(quality))
            }
        }
        val q44 = AudioQuality(44_100, 24)
        assertEquals(45, q44.framesForMs(1))
        assertEquals(221, q44.framesForMs(5))
        assertEquals(5, q44.msForFrames(221))
    }

    @Test fun liveSessionSettingsAreImmutableAndDeviceStatsDoNotLeak() {
        val selected = BridgeState().withQuality(q, custom)
        assertEquals(custom, selected.tuning)
        for (phase in Phase.entries - Phase.IDLE) {
            val live = selected.copy(phase = phase)
            assertEquals(live, live.withQuality(q, custom.copy(queueMs = 80)))
        }
        val active = selected.onEvent("UP").withPlaybackInfo("active").copy(recordInfo = "active")
        assertEquals("active", active.playbackInfo)
        for (ended in listOf(active.finished(null), active.onEvent("SLEEP"), active.onEvent("WAIT"),
            active.onEvent("UNPLUGGED"), active.finished("UNCERTAIN"))) {
            assertNull(ended.withPlaybackInfo("late").playbackInfo)
            assertNull(ended.recordInfo)
            assertEquals(custom, ended.tuning)
        }
    }

    @Test fun hardwareFallbackIsVisibleWithoutOverwritingManualSelections() {
        val state = BridgeState(phase = Phase.STARTING, quality = q, tuning = custom)
        val usb = state.withTransportNotice("UAC2: requested req_number=25, using 8")
        assertTrue(usb.transportNotice!!.contains("8 个 USB 请求"))
        val pcm = usb.onEvent("UP").withTransportNotice(
            "/dev/snd/pcmC1D0c: requested period=96 x 7, poll=3 ms; using period=96 x 4 (384 frames), poll=3 ms")
        assertTrue(pcm.transportNotice!!.contains("电脑到手机"))
        assertTrue(pcm.transportNotice!!.contains("共 4 个周期"))
        assertEquals(custom, pcm.tuning)
        assertEquals(pcm, pcm.withTransportNotice("su: some other message"))
        assertEquals(pcm, pcm.withTransportNotice("UAC2: requested req_number=25, using unknown"))
        assertNull(pcm.finished(null).withTransportNotice("UAC2 feedback unavailable: missing").transportNotice)
    }
}
