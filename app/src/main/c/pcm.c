#include "pcm.h"

#include <errno.h>
#include <fcntl.h>
#include <limits.h>
#include <sound/asound.h>
#include <stdio.h>
#include <string.h>
#include <sys/ioctl.h>
#include <unistd.h>

static void set_interval(struct snd_pcm_hw_params *hw, int key, unsigned value) {
  hw->intervals[key - SNDRV_PCM_HW_PARAM_FIRST_INTERVAL] =
      (struct snd_interval){.min = value, .max = value, .integer = 1};
}

static int hw_params(int fd, bool capture, struct audio_format fmt, unsigned period, unsigned ring) {
  struct snd_pcm_hw_params hw = {.rmask = UINT_MAX};
  hw.masks[SNDRV_PCM_HW_PARAM_ACCESS].bits[0] = 1u << SNDRV_PCM_ACCESS_RW_INTERLEAVED;
  const unsigned code = fmt.bytes == 2 ? SNDRV_PCM_FORMAT_S16_LE :
                        fmt.bytes == 3 ? SNDRV_PCM_FORMAT_S24_3LE : SNDRV_PCM_FORMAT_S32_LE;
  // S24_3LE is bit 32, i.e. the first bit of the second ALSA mask word.
  hw.masks[SNDRV_PCM_HW_PARAM_FORMAT].bits[code / 32] = 1u << (code % 32);
  hw.masks[SNDRV_PCM_HW_PARAM_SUBFORMAT].bits[0] = 1u << SNDRV_PCM_SUBFORMAT_STD;

  // HW_PARAMS also refines the derived byte/time intervals. Leave them open.
  for (size_t i = 0; i < sizeof(hw.intervals) / sizeof(hw.intervals[0]); ++i)
    hw.intervals[i].max = UINT_MAX;
  set_interval(&hw, SNDRV_PCM_HW_PARAM_CHANNELS, capture ? 2 : 1);
  set_interval(&hw, SNDRV_PCM_HW_PARAM_RATE, fmt.rate);
  set_interval(&hw, SNDRV_PCM_HW_PARAM_PERIOD_SIZE, period);
  set_interval(&hw, SNDRV_PCM_HW_PARAM_PERIODS, ring / period);
  set_interval(&hw, SNDRV_PCM_HW_PARAM_BUFFER_SIZE, ring);
  return ioctl(fd, SNDRV_PCM_IOCTL_HW_PARAMS, &hw);
}

static int xferi(int fd, bool capture, void *data, int frames) {
  struct snd_xferi xfer = {.buf = data, .frames = (snd_pcm_uframes_t)frames};
  unsigned request = capture ? SNDRV_PCM_IOCTL_READI_FRAMES : SNDRV_PCM_IOCTL_WRITEI_FRAMES;
  if (ioctl(fd, request, &xfer) < 0) return -1;
  // The ioctl returns zero on success; result contains the actual frame count.
  if (xfer.result < 0) {
    errno = (int)-xfer.result;
    return -1;
  }
  return (int)xfer.result;
}

// Exactly one playback fd per helper process. Capture never needs priming.
static int playback_ring;

static int prepare_and_start(int fd, bool capture) {
  if (ioctl(fd, SNDRV_PCM_IOCTL_PREPARE, NULL) < 0) return -1;
  if (!capture) {
    // ALSA rejects START on empty playback. Fill the entire prepared ring so
    // pcm_write only gains space when u_audio completes USB IN requests.
    static const uint8_t silence[16 * MAX_MONO_BYTES] = {0};
    int n = xferi(fd, false, (void *)silence, playback_ring);
    if (n < 0) return -1;
    if (n != playback_ring) {
      errno = EIO;
      return -1;
    }
  }
  return ioctl(fd, SNDRV_PCM_IOCTL_START, NULL);
}

int pcm_open(int card, bool capture, struct audio_format fmt) {
  if (card < 0 || !valid_format(fmt)) {
    errno = EINVAL;
    return -1;
  }
  char path[32];
  snprintf(path, sizeof(path), "/dev/snd/pcmC%dD0%c", card, capture ? 'c' : 'p');
  int fd = open(path, (capture ? O_RDONLY : O_WRONLY) | O_NONBLOCK | O_CLOEXEC);
  if (fd < 0) return -1;

  // u_audio allocates physically contiguous memory. Even a 60 KiB ring can
  // fail on a fragmented phone. Retry with fewer periods, never change format.
  int error;
  int period = block_frames(fmt), ring = buffer_frames(fmt);
  const char *stage = "HW_PARAMS";
  while (hw_params(fd, capture, fmt, period, ring) < 0) {
    if (ring / period < 8) goto fail;  // Never go below u_audio's 4 periods.
    if (errno == ENOMEM) {
      ring /= 2;
    } else if (errno == EINVAL && period * 2 * fmt.bytes * (capture ? 2 : 1) <= 4096) {
      period *= 2;
    } else goto fail;
  }
  if (ring != buffer_frames(fmt)) fprintf(stderr, "ALSA: using smaller ring (%d frames)\n", ring);

  struct snd_pcm_sw_params sw = {
      .period_step = 1,
      .avail_min = 1,
      .xfer_align = 1,
      .start_threshold = ring + 1,  // explicit START, even after priming
      .stop_threshold = ring,
  };
  stage = "SW_PARAMS";
  if (ioctl(fd, SNDRV_PCM_IOCTL_SW_PARAMS, &sw) < 0) goto fail;
  stage = "prepare/start";
  if (!capture) playback_ring = ring;
  if (prepare_and_start(fd, capture) < 0) goto fail;
  return fd;

fail:
  error = errno;
  close(fd);
  fprintf(stderr, "%s: %s: %s\n", path, stage, strerror(error));
  errno = error;
  return -1;
}

static int transfer(int fd, bool capture, void *data, int frames, struct audio_format fmt) {
  if (frames == 0) return 0;
  if (frames < 0 || !data || !valid_format(fmt)) {
    errno = EINVAL;
    return -1;
  }
  int n = xferi(fd, capture, data, frames);
  if (n >= 0) return n;
  if (errno == EAGAIN || errno == EINTR) return 0;
  if (errno == EPIPE || errno == ESTRPIPE) {
    // Rate-limit diagnostic messages during a persistent device fault.
    static unsigned xruns[2];
    unsigned count = ++xruns[capture];
    if (count == 1 || count % 100 == 0)
      fprintf(stderr, "ALSA %s: XRUN count=%u\n", capture ? "capture" : "playback", count);
    return prepare_and_start(fd, capture);
  }
  return -1;
}

int pcm_read(int fd, uint8_t *data, int frames, struct audio_format fmt) {
  return transfer(fd, true, data, frames, fmt);
}

int pcm_write(int fd, const uint8_t *data, int frames, struct audio_format fmt) {
  return transfer(fd, false, (void *)data, frames, fmt);
}
