#ifndef PHONE_AS_AUDIO_PCM_H
#define PHONE_AS_AUDIO_PCM_H

#include <stdbool.h>
#include <stdint.h>
#include "quality.h"

// UAC2 device 0. Returns a started, nonblocking fd owned by
// the caller (use close), or -1 with errno set. Playback starts full of silence
// so positive writes indicate that the gadget has consumed queued frames.
// A smaller DMA ring on retry may lower the session's safe poll_ms.
int pcm_open(int card, bool capture, struct audio_format *session);

// Counts are frames, not samples or bytes. A short transfer is valid; 0 means
// retry on the next tick (including after XRUN recovery), -1 is fatal (errno).
int pcm_read(int fd, uint8_t *data, int frames, struct audio_format fmt);         // stereo
int pcm_write(int fd, const uint8_t *data, int frames, struct audio_format fmt);  // mono

#endif
