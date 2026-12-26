package dev.redstar.phoneasaudio

import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioTrack
import android.os.Build
import android.util.Log

/** Both real playback and the calibrator use the same stream, format, builder,
 * allocation and effective limits. No test-only device or system-wide settings. */
internal object PlaybackTrack {
    private fun open(config: AudioSessionConfig, fast: Boolean): AudioTrack {
        val q = config.quality
        val tuning = config.tuning
        val stereo = AudioFormat.CHANNEL_OUT_STEREO
        val pcm = PhoneAudio.encoding(q)
        val minimum = AudioTrack.getMinBufferSize(q.sampleRate, stereo, pcm)
        val usage = if (tuning.gameUsage) AudioAttributes.USAGE_GAME else AudioAttributes.USAGE_MEDIA
        return AudioTrack.Builder()
            .setAudioAttributes(AudioAttributes.Builder().setUsage(usage)
                .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC).build())
            .setPerformanceMode(if (fast) AudioTrack.PERFORMANCE_MODE_LOW_LATENCY else AudioTrack.PERFORMANCE_MODE_NONE)
            .setAudioFormat(AudioFormat.Builder().setEncoding(pcm).setSampleRate(q.sampleRate).setChannelMask(stereo).build())
            .setBufferSizeInBytes(q.bufferBytes(minimum, stereo = true, tuning = tuning))
            .setTransferMode(AudioTrack.MODE_STREAM)
            .build()
    }

    fun create(config: AudioSessionConfig, allowFallback: Boolean): AudioTrack {
        val result = try {
            open(config, config.tuning.lowLatency)
        } catch (e: UnsupportedOperationException) {
            if (!allowFallback || !config.tuning.lowLatency) throw e
            Log.i("PhoneAsAudio", "Fast output unavailable; retrying the same PCM format")
            open(config, false)
        }
        try {
            check(result.state == AudioTrack.STATE_INITIALIZED && result.sampleRate == config.quality.sampleRate &&
                result.audioFormat == PhoneAudio.encoding(config.quality))
            return result
        } catch (e: Exception) {
            result.release()
            throw e
        }
    }

    fun setLimit(track: AudioTrack, config: AudioSessionConfig) =
        track.setBufferSizeInFrames(config.playbackFrames).takeIf { it > 0 } ?: track.bufferSizeInFrames

    fun prime(track: AudioTrack, config: AudioSessionConfig, limit: Int): Int {
        val request = minOf(config.prebufferFrames, limit)
        return if (Build.VERSION.SDK_INT >= 31) {
            minOf(limit, track.setStartThresholdInFrames(request))
        } else {
            // On API 29–30 restore the full limit after the mixer starts reading.
            track.setBufferSizeInFrames(request).takeIf { it > 0 } ?: track.bufferSizeInFrames
        }.also { check(it > 0) }
    }
}
