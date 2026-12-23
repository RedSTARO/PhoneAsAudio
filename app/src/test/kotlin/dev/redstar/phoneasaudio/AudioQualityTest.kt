package dev.redstar.phoneasaudio

import org.junit.Assert.*
import org.junit.Test

class AudioQualityTest {
    @Test fun supportedFormatsMatchPipeGeometryAndWholeFrames() {
        val frames = mapOf(16_000 to 80, 24_000 to 120, 32_000 to 160, 44_100 to 220, 48_000 to 240,
            88_200 to 441, 96_000 to 480, 176_400 to 441, 192_000 to 480)
        assertEquals(frames.keys.toList(), AudioQuality.sampleRates)
        assertEquals(listOf(16, 24, 32), AudioQuality.bitDepths)
        for ((rate, block) in frames) for (bits in AudioQuality.bitDepths) {
            val q = AudioQuality(rate, bits)
            assertEquals(block, q.blockFrames)
            assertEquals(block * (bits / 8), q.micBytes)
            assertEquals(2 * q.micBytes, q.stereoBytes)
            assertTrue(q.stereoBytes + 5 <= 4096)
            assertEquals(0, q.bufferBytes(32_001, stereo = true) % q.stereoFrameBytes)
            assertEquals(0, q.bufferBytes(32_001, stereo = false) % q.bytesPerSample)
            assertTrue(q.bufferBytes(32_001, stereo = false) >= 32_001)
            assertEquals(rate * 140 / 1000 * q.stereoFrameBytes, q.bufferBytes(1, stereo = true))
            assertEquals(rate / 25 * q.bytesPerSample, q.bufferBytes(1, stereo = false))
        }
        assertEquals("44.1 kHz · 24 位", AudioQuality(44_100, 24).label)
        assertEquals("176.4 kHz · 32 位", AudioQuality(176_400, 32).label)
        assertEquals("48 kHz · 16 位", BridgeState().quality.label)
    }

    @Test fun rejectInvalidSettingsAndUnavailableEncodings() {
        assertThrows(IllegalArgumentException::class.java) { AudioQuality(47_999, 24) }
        assertThrows(IllegalArgumentException::class.java) { AudioQuality(48_000, 20) }
        assertThrows(IllegalArgumentException::class.java) { AudioQuality().bufferBytes(-2, stereo = true) }
        for ((rate, depth) in listOf(0 to 16, 44_100 to 64, 384_000 to 32)) {
            assertEquals(AudioQuality.Default, AudioQuality.fromSettings(rate, depth, 37))
        }
        for (bits in listOf(24, 32)) {
            assertEquals(AudioQuality.Default, AudioQuality.fromSettings(96_000, bits, 30))
            assertEquals(AudioQuality(96_000, bits), AudioQuality.fromSettings(96_000, bits, 31))
        }
        assertEquals(AudioQuality(44_100, 16), AudioQuality.fromSettings(44_100, 16, 29))
    }

    @Test fun qualityCanOnlyChangeWhenNoSessionOrRecoveryIsActive() {
        val requested = AudioQuality(96_000, 24)
        for (phase in Phase.entries) {
            val state = BridgeState(phase = phase)
            val result = state.withQuality(requested)
            assertEquals(if (phase == Phase.IDLE) requested else AudioQuality.Default, result.quality)
        }
        val selected = BridgeState().withQuality(requested)
        assertEquals(requested, selected.onEvent("UP").onEvent("UNPLUGGED").finished(null).quality)
        val pending = selected.finished("RESTORE")
        assertEquals(pending, pending.withQuality(AudioQuality.Default))
        assertFalse(pending.suggestDefaultQuality)
        for (error in listOf("USB_SPEED", "QUALITY", "FORMAT", "TRACK", "RECORD", "PLAYBACK", "CAPTURE")) {
            val failed = selected.finished(error)
            assertTrue(failed.suggestDefaultQuality)
            val reset = failed.withQuality(AudioQuality.Default)
            assertFalse(reset.suggestDefaultQuality)
            assertNull(reset.error)
            assertTrue(reset.canStart)
        }
        assertFalse(selected.finished("ROOT").suggestDefaultQuality)
    }

    @Test fun highSpeedAdviceMatchesActiveChannels() {
        assertFalse(AudioQuality.Default.requiresHighSpeed(true, true))
        assertFalse(AudioQuality(96_000, 24).requiresHighSpeed(true, true))
        assertTrue(AudioQuality(96_000, 32).requiresHighSpeed(true, true))
        assertFalse(AudioQuality(96_000, 32).requiresHighSpeed(true, false))
        assertTrue(AudioQuality(192_000, 16).requiresHighSpeed(false, true))
    }
}
