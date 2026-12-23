#ifndef PHONE_AUDIO_QUALITY_H
#define PHONE_AUDIO_QUALITY_H

#include <stdbool.h>

// Shared by USB descriptors, both ALSA streams and the pipe protocol. Kotlin's
// AudioQuality uses the same whitelist and block geometry for one whole session.
struct audio_format {
    int rate;
    int bytes; // per channel: S16_LE, S24_3LE (packed), S32_LE
};

static inline bool valid_format(struct audio_format f) {
    if (f.bytes < 2 || f.bytes > 4) return false;
    switch (f.rate) {
        case 16000: case 24000: case 32000:
        case 44100: case 48000: case 88200:
        case 96000: case 176400: case 192000: return true;
        default: return false;
    }
}

// ~5 ms per block, or ~2.5 ms above 96 kHz. Even at 192 kHz / 32 bit
// the stereo packet and header fit an atomic 4096-byte pipe write. At 44.1 kHz
// use 220 whole frames; ALSA drives the clock, not a fixed 5 ms timer.
enum { MAX_BLOCK_FRAMES = 480, MAX_MONO_BYTES = MAX_BLOCK_FRAMES * 4 };

static inline int block_frames(struct audio_format f) {
    return f.rate / (f.rate > 96000 ? 400 : 200);
}

static inline int buffer_frames(struct audio_format f) {
    return block_frames(f) * (f.rate > 96000 ? 16 : 8);
}

#endif
