#ifndef PHONE_AUDIO_QUALITY_H
#define PHONE_AUDIO_QUALITY_H

#include <stdbool.h>

// One session, shared by USB descriptors, both ALSA streams and the pipe.
// Even 480 stereo S32_LE frames plus the header fit one atomic 4096-byte write.
enum {
    MAX_BLOCK_FRAMES = 480, MAX_MONO_BYTES = MAX_BLOCK_FRAMES * 4,
    MIN_PERIODS = 4, MAX_PERIODS = 16, MAX_MIC_BLOCKS = 32,
};

struct audio_format {
    int rate;
    int bytes; // per channel: S16_LE, S24_3LE (packed), S32_LE
    int block_frames;
    int capture_periods;  // stereo USB OUT (computer to phone)
    int playback_periods; // mono USB IN (phone to computer)
    int requests;
    int poll_ms;
    int mic_blocks;
    int feedback_ppm;
};

// Leave at least half the ring for scheduling jitter, even on a DMA retry.
static inline int half_ring_ms(int rate, int frames) {
    return 1000 * frames / (2 * rate);
}

static inline bool valid_format(struct audio_format f) {
    if (f.bytes < 2 || f.bytes > 4) return false;
    switch (f.rate) {
        case 16000: case 24000: case 32000:
        case 44100: case 48000: case 88200:
        case 96000: case 176400: case 192000: break;
        default: return false;
    }
    if (f.block_frames < (f.rate + 999) / 1000 || f.block_frames > f.rate / 100 ||
        f.block_frames > MAX_BLOCK_FRAMES ||
        f.capture_periods < MIN_PERIODS || f.capture_periods > MAX_PERIODS ||
        f.playback_periods < MIN_PERIODS || f.playback_periods > MAX_PERIODS) return false;
    const int periods = f.capture_periods < f.playback_periods ? f.capture_periods : f.playback_periods;
    return f.requests >= 2 && f.requests <= 64 &&
           f.poll_ms >= 1 && f.poll_ms <= 5 && f.poll_ms <= half_ring_ms(f.rate, f.block_frames * periods) &&
           f.mic_blocks >= 2 && f.mic_blocks <= MAX_MIC_BLOCKS &&
           f.feedback_ppm >= 0 && f.feedback_ppm <= 1000;
}

#endif
