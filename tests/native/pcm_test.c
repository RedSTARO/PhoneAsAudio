// Exercise the real PCM code against an in-memory ALSA device, never /dev/snd.
#include <errno.h>
#include <fcntl.h>
#include <limits.h>
#include <sound/asound.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/ioctl.h>
#include <unistd.h>
#include "../../app/src/main/c/pcm.h"

enum { FD = 42, FRAMES = 16 };
static uint8_t samples[FRAMES * 2 * 4];
static struct device {
    struct audio_format fmt;
    unsigned period, ring, no_memory;
    bool capture, retry, short_prime;
    int result;
    enum { CLOSED, HW, SW, PREPARE, PRIME, START, RUNNING } state;
} dev;

#define CHECK(expr) do { if (!(expr)) { \
    fprintf(stderr, "%s:%d (%d Hz, %d bit, %s): %s\n", __func__, __LINE__, \
            dev.fmt.rate, dev.fmt.bytes * 8, dev.capture ? "capture" : "playback", #expr); \
    exit(1); \
} } while (0)

static int fake_open(const char *path, int flags) {
    CHECK(dev.state == CLOSED && dev.ring);
    CHECK(!strcmp(path, dev.capture ? "/dev/snd/pcmC7D0c" : "/dev/snd/pcmC7D0p"));
    CHECK(flags == ((dev.capture ? O_RDONLY : O_WRONLY) | O_NONBLOCK | O_CLOEXEC));
    dev.state = HW;
    return FD;
}

static int fake_close(int fd) {
    CHECK(fd == FD && dev.state != CLOSED);
    dev.state = CLOSED;
    return 0;
}

static void exact(const struct snd_pcm_hw_params *hw, int key, unsigned value) {
    const struct snd_interval *i = &hw->intervals[key - SNDRV_PCM_HW_PARAM_FIRST_INTERVAL];
    CHECK(i->min == value && i->max == value && i->integer);
    CHECK(!i->empty && !i->openmin && !i->openmax);
}

static void check_hw(const struct snd_pcm_hw_params *hw) {
    static const struct snd_mask formats[] = {
        [2] = {.bits = {1u << SNDRV_PCM_FORMAT_S16_LE}},
        [3] = {.bits = {0, 1}}, // S24_3LE is bit 32, not the padded S24_LE.
        [4] = {.bits = {1u << SNDRV_PCM_FORMAT_S32_LE}},
    };
    CHECK(hw->rmask == UINT_MAX);
    CHECK(hw->masks[SNDRV_PCM_HW_PARAM_ACCESS].bits[0] == 1u << SNDRV_PCM_ACCESS_RW_INTERLEAVED);
    CHECK(!memcmp(&hw->masks[SNDRV_PCM_HW_PARAM_FORMAT], &formats[dev.fmt.bytes], sizeof(struct snd_mask)));
    CHECK(hw->masks[SNDRV_PCM_HW_PARAM_SUBFORMAT].bits[0] == 1u << SNDRV_PCM_SUBFORMAT_STD);
    exact(hw, SNDRV_PCM_HW_PARAM_RATE, dev.fmt.rate);
    exact(hw, SNDRV_PCM_HW_PARAM_CHANNELS, dev.capture ? 2 : 1);
    exact(hw, SNDRV_PCM_HW_PARAM_PERIOD_SIZE, dev.period);
    exact(hw, SNDRV_PCM_HW_PARAM_PERIODS, dev.ring / dev.period);
    exact(hw, SNDRV_PCM_HW_PARAM_BUFFER_SIZE, dev.ring);
}

static int fake_ioctl(int fd, unsigned request, void *arg) {
    CHECK(fd == FD);
    switch (request) {
    case SNDRV_PCM_IOCTL_HW_PARAMS:
        CHECK(dev.state == HW);
        check_hw(arg);
        if (dev.no_memory) {
            dev.no_memory--;
            dev.ring /= 2;
            errno = ENOMEM;
            return -1;
        }
        if (dev.retry) {
            dev.retry = false;
            dev.period *= 2; // Retry with fewer periods, not a larger ring.
            errno = EINVAL;
            return -1;
        }
        dev.state = SW;
        break;
    case SNDRV_PCM_IOCTL_SW_PARAMS: {
        const struct snd_pcm_sw_params *sw = arg;
        CHECK(dev.state == SW && sw->avail_min == 1);
        CHECK(sw->start_threshold == dev.ring + 1 && sw->stop_threshold == dev.ring);
        dev.state = PREPARE;
        break;
    }
    case SNDRV_PCM_IOCTL_PREPARE:
        CHECK(dev.state == PREPARE);
        dev.state = dev.capture ? START : PRIME;
        break;
    case SNDRV_PCM_IOCTL_START:
        CHECK(dev.state == START);
        dev.state = RUNNING;
        break;
    case SNDRV_PCM_IOCTL_READI_FRAMES:
    case SNDRV_PCM_IOCTL_WRITEI_FRAMES: {
        struct snd_xferi *x = arg;
        CHECK(request == (dev.capture ? SNDRV_PCM_IOCTL_READI_FRAMES : SNDRV_PCM_IOCTL_WRITEI_FRAMES));
        if (dev.state == PRIME) {
            CHECK(x->frames == dev.ring && x->buf);
            const uint8_t *p = x->buf;
            for (size_t i = 0; i < dev.ring * dev.fmt.bytes; i++) CHECK(p[i] == 0);
            x->result = dev.ring - dev.short_prime;
            if (!dev.short_prime) dev.state = START;
            break;
        }
        CHECK(dev.state == RUNNING && x->buf == samples && x->frames == FRAMES);
        if (dev.result == -EPIPE || dev.result == -ESTRPIPE) dev.state = PREPARE;
        // Exercise both ways an ALSA transfer can report an error.
        if (dev.result == -EPIPE || dev.result == -EAGAIN) { errno = -dev.result; return -1; }
        x->result = dev.result;
        break;
    }
    default: CHECK(false);
    }
    return 0;
}

#define open fake_open
#define close fake_close
#define ioctl fake_ioctl
#include "../../app/src/main/c/pcm.c"

static void io(int result, int expected) {
    dev.result = result;
    int n = dev.capture ? pcm_read(FD, samples, FRAMES, dev.fmt)
                        : pcm_write(FD, samples, FRAMES, dev.fmt);
    CHECK(n == expected && dev.state == RUNNING);
    if (n < 0) CHECK(errno == -result);
}

struct geometry { int rate, block, periods; };

static void exercise(struct geometry g, int bytes, bool capture) {
    dev = (struct device){.fmt = {g.rate, bytes}, .capture = capture, .retry = g.rate == 48000,
                          .period = g.block, .ring = g.block * g.periods};
    CHECK(valid_format(dev.fmt) && block_frames(dev.fmt) == g.block);
    CHECK(buffer_frames(dev.fmt) == g.block * g.periods);
    CHECK(pcm_open(7, capture, dev.fmt) == FD && dev.state == RUNNING);
    io(7, 7);
    io(-EAGAIN, 0);
    io(-EINTR, 0);
    io(-EPIPE, 0);
    io(-ESTRPIPE, 0);
    io(FRAMES, FRAMES);
    io(-EIO, -1);
    close(FD);
}

int main(void) {
    // Independent expected geometry, including 44.1 kHz rounding and the >96 kHz switch.
    static const struct geometry cases[] = {
        {16000, 80, 8}, {24000, 120, 8}, {32000, 160, 8},
        {44100, 220, 8}, {48000, 240, 8}, {88200, 441, 8},
        {96000, 480, 8}, {176400, 441, 16}, {192000, 480, 16},
    };
    const struct audio_format invalid[] = {{22050, 2}, {48000, 1}, {48000, 5}};
    for (size_t i = 0; i < sizeof(invalid) / sizeof(invalid[0]); i++) {
        CHECK(!valid_format(invalid[i]));
        CHECK(pcm_open(7, false, invalid[i]) == -1 && errno == EINVAL);
    }
    for (size_t i = 0; i < sizeof(cases) / sizeof(cases[0]); i++) {
        for (int bytes = 2; bytes <= 4; bytes++) {
            exercise(cases[i], bytes, false);
            exercise(cases[i], bytes, true);
        }
    }
    puts("PASS: PCM 9 rates x S16_LE/S24_3LE/S32_LE x stereo/mono, periods, silence, XRUN recovery");
    for (int capture = 0; capture < 2; capture++) {
        dev = (struct device){.fmt = {192000, 4}, .period = 480, .ring = 7680,
                              .capture = capture, .no_memory = 2};
        CHECK(pcm_open(7, capture, dev.fmt) == FD && dev.ring == 1920);
        io(-EPIPE, 0); // recovery must prime the negotiated ring, not the default
        io(7, 7);
        close(FD);
    }
    dev = (struct device){.fmt = {192000, 4}, .period = 480, .ring = 7680, .no_memory = 3};
    CHECK(pcm_open(7, false, dev.fmt) == -1 && errno == ENOMEM && dev.state == CLOSED);
    puts("PASS: smaller contiguous DMA ring on ENOMEM, bounded retry and recovery");
    fprintf(stderr, "Injecting short PCM silence write below\n");
    dev = (struct device){.fmt = {192000, 4}, .period = 480, .ring = 480 * 16, .short_prime = true};
    CHECK(pcm_open(7, false, dev.fmt) == -1 && errno == EIO && dev.state == CLOSED);
    puts("PASS: PCM rejects invalid formats and closes after incomplete priming");
    return 0;
}
