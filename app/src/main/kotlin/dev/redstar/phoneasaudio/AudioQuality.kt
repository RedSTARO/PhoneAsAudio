package dev.redstar.phoneasaudio

/** One immutable format for the lifetime of a USB enumeration. See quality.h. */
data class AudioQuality(val sampleRate: Int = 48_000, val bitDepth: Int = 16) {
    init {
        require(sampleRate in sampleRates && bitDepth in bitDepths)
    }

    val bytesPerSample = bitDepth / 8
    val stereoFrameBytes = 2 * bytesPerSample
    // Whole frames, not a timed sleep. 44.1 kHz uses 220 frames per block.
    val blockFrames = sampleRate / if (sampleRate > 96_000) 400 else 200
    val micBytes = blockFrames * bytesPerSample
    val stereoBytes = blockFrames * stereoFrameBytes
    val label get() = "${khz(sampleRate)} kHz · $bitDepth 位"

    fun requiresHighSpeed(speaker: Boolean, microphone: Boolean): Boolean {
        val channels = (if (speaker) 2 else 0) + (if (microphone) 1 else 0)
        return sampleRate > 96_000 || sampleRate * bytesPerSample * channels > 900_000
    }

    // AudioRecord/Track require complete frames even if a vendor minimum isn't aligned.
    fun bufferBytes(minimum: Int, stereo: Boolean): Int {
        require(minimum > 0)
        val frame = if (stereo) stereoFrameBytes else bytesPerSample
        // A deep-buffer media route can consume 40 ms in a single mixer cycle.
        // Reserve headroom on both sides of the initial 100 ms playback fill.
        val target = sampleRate * (if (stereo) 140 else 40) / 1000
        return maxOf(target, (minimum + frame - 1) / frame) * frame
    }

    companion object {
        val sampleRates = listOf(16_000, 24_000, 32_000, 44_100, 48_000, 88_200, 96_000, 176_400, 192_000)
        val bitDepths = listOf(16, 24, 32)
        val Default = AudioQuality()

        fun khz(rate: Int): String = if (rate % 1000 == 0) (rate / 1000).toString()
            else "${rate / 1000}.${rate % 1000 / 100}"

        // Android 12 introduced the integer PCM encodings for 24/32-bit audio.
        fun supportsDepth(bits: Int, sdk: Int) = bits == 16 || (sdk >= 31 && bits in bitDepths)

        fun fromSettings(rate: Int, bits: Int, sdk: Int): AudioQuality =
            if (rate in sampleRates && supportsDepth(bits, sdk)) AudioQuality(rate, bits) else Default
    }
}
