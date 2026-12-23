// Run the real streaming loop on a deterministic clock with synthetic audio.
// No Android audio services, ALSA devices, USB controllers or root access.
#include <assert.h>
#include <errno.h>
#include <poll.h>
#include <sound/asound.h>
#include <stdint.h>
#include <stdio.h>
#include <string.h>
#include <sys/ioctl.h>
#include <time.h>
#include <unistd.h>
#include "../../app/src/main/c/gadget.h"
#include "../../app/src/main/c/pcm.h"

enum { SPEAKER_FD = 42, MIC_FD = 43, CTL_FD = 44, CARD = 5 };
enum direction { DUPLEX, SPEAKER, MIC };
enum scenario { NORMAL, LEGACY, NO_HEARTBEAT, WRONG_RATE, FULL_SPEED, PIPE_FULL, FEEDBACK, NO_FEEDBACK };
static enum direction direction;
static enum scenario scenario;
static struct audio_format expected;
static int block, elapsed, packets, packet_frames, mic_frames, activations, stops, resets, sent;
static bool detached, sleeping, stalled;
static int read_count, write_retries, feedback_sent, feedback_writes;

static void check_format(struct audio_format fmt) {
    assert(fmt.rate == expected.rate && fmt.bytes == expected.bytes);
}

static int fake_time(clockid_t id, struct timespec *t) {
    assert(id == CLOCK_MONOTONIC);
    t->tv_sec = 100 + elapsed / 1000;
    t->tv_nsec = (elapsed % 1000) * 1000000L;
    return 0;
}

static int tick(struct pollfd *fds, nfds_t count, int ms) {
    assert(count == 1 && fds[0].fd == STDIN_FILENO);
    elapsed += ms;
    assert(elapsed < 8000);
    return 0;
}

enum usb_state gadget_state(void) {
    if (elapsed < 70) return USB_WAITING;
    if (elapsed < 450) return USB_READY;
    if (elapsed < 600) return USB_SLEEP;
    return scenario == NO_HEARTBEAT ? USB_READY : USB_DETACHED;
}

bool gadget_full_speed(void) {
    return scenario == FULL_SPEED;
}

static int rate(int fd, unsigned long cmd, void *data) {
    assert(fd == CTL_FD);
    struct snd_ctl_elem_value *v = data;
    assert(v->id.iface == SNDRV_CTL_ELEM_IFACE_PCM);
    if (cmd == SNDRV_CTL_IOCTL_ELEM_WRITE) {
        const int pitches[] = {1000500, 999500, 1000000};
        assert(direction == SPEAKER && feedback_writes < 3);
        assert(!strcmp((char *)v->id.name, "Capture Pitch 1000000"));
        assert(v->value.integer.value[0] == pitches[feedback_writes++]);
        if (scenario == NO_FEEDBACK) { errno = ENOENT; return -1; }
        return 0;
    }
    assert(direction != SPEAKER && cmd == SNDRV_CTL_IOCTL_ELEM_READ);
    assert(!strcmp((char *)v->id.name, "Playback Rate"));
    if (scenario == LEGACY) { errno = ENOENT; return -1; }
    int hz = scenario == WRONG_RATE ? 48000 : expected.rate;
    v->value.integer.value[0] = elapsed >= 150 && elapsed < 310 ? hz : 0;
    return 0;
}

static int close_mic(int fd) {
    assert(fd == MIC_FD);
    return 0;
}

static ssize_t output(int fd, const void *data, size_t n) {
    const uint8_t *b = data;
    assert(fd == STDOUT_FILENO && n >= 5 && b[0] == 'P' && b[1] == 'A');
    assert(n == 5u + b[3] * 256u + b[4]);
    if (b[2] == 'A') {
        assert(direction != MIC && gadget_state() == USB_READY);
        assert(n == 5u + packet_frames * 2 * expected.bytes && n <= 4096);
        for (size_t i = 0; i < n - 5; i++) assert(b[5 + i] == (uint8_t)(packets + i));
        if (scenario == PIPE_FULL && packets == 4 && write_retries < 12) {
            write_retries++;
            errno = EAGAIN;
            return -1;
        }
        packets++;
    } else {
        assert(b[2] == 'S');
        char evt[32] = {0};
        assert(n - 5 < sizeof(evt));
        memcpy(evt, b + 5, n - 5);
        if (!strcmp(evt, "MIC_ON")) {
            assert(elapsed >= 150 && elapsed < 310 && direction != SPEAKER);
            activations++;
        }
        if (!strcmp(evt, "MIC_OFF")) stops++;
        if (!strcmp(evt, "UNPLUGGED")) detached = true;
        if (!strcmp(evt, "SLEEP")) sleeping = true;
    }
    return n;
}

// A nonzero pattern distinguishes silence and catches byte shifts even within
// packed 24-bit samples or across two consecutive mono blocks.
static uint8_t mic_byte(int offset) {
    return 1 + offset % 251;
}

static ssize_t input(int fd, void *data, size_t n) {
    assert(fd == STDIN_FILENO);
    if ((scenario == FEEDBACK || scenario == NO_FEEDBACK) && feedback_sent < 4 &&
        elapsed >= 150 + feedback_sent * 50) {
        assert(n == 1);
        *(char *)data = "++-K"[feedback_sent++];
        return 1;
    }
    int payload = block * expected.bytes;
    if (sent == 12 && !stalled) { // EAGAIN in the middle of a sample
        stalled = true;
    } else if (activations && sent < 2 * (payload + 1)) {
        int pos = sent % (payload + 1);
        if (!pos) {
            assert(n == 1);
            *(uint8_t *)data = 'M';
            sent++;
            return 1;
        }
        assert(n == (size_t)(payload + 1 - pos));
        int k = n > 11 ? 11 : (int)n;
        int offset = sent / (payload + 1) * payload + pos - 1;
        for (int i = 0; i < k; i++) ((uint8_t *)data)[i] = mic_byte(offset + i);
        sent += k;
        return k;
    }
    errno = EAGAIN;
    return -1;
}

int pcm_open(int card, bool capture, struct audio_format fmt) {
    check_format(fmt);
    assert(card == CARD && !capture);
    resets++;
    return MIC_FD;
}

int pcm_read(int fd, uint8_t *data, int frames, struct audio_format fmt) {
    check_format(fmt);
    assert(fd == SPEAKER_FD && frames == block);
    // USB stops completing requests before the next UDC state poll.
    if (gadget_state() != USB_READY) return 0;
    assert(read_count++ == packets); // a pending packet must be retried before the next read
    packet_frames = packets % 2 ? frames / 2 - 1 : frames;
    for (int i = 0; i < packet_frames * 2 * fmt.bytes; i++) data[i] = (uint8_t)(packets + i);
    return packet_frames;
}

int pcm_write(int fd, const uint8_t *data, int frames, struct audio_format fmt) {
    check_format(fmt);
    assert(fd == MIC_FD && direction != SPEAKER && frames > 0);
    if (gadget_state() != USB_READY || elapsed < 150 || elapsed >= 310) return 0;
    int n = frames > 37 ? 37 : frames;
    if (*data) {
        assert(mic_frames + frames <= 2 * block);
        for (int i = 0; i < n * fmt.bytes; i++) assert(data[i] == mic_byte(mic_frames * fmt.bytes + i));
        mic_frames += n;
    } else {
        assert(frames == block);
        for (int i = 0; i < n * fmt.bytes; i++) assert(!data[i]);
    }
    return n;
}

// No entry point below calls gadget_init or run_audio. Keep the test binary
// independent of the real gadget and PCM implementations.
const char *gadget_init(void) { return "NOT_AVAILABLE"; }
const char *gadget_probe(bool *a, bool *b) { (void)a; (void)b; return "NOT_AVAILABLE"; }
const char *gadget_start(bool a, bool b, struct audio_format fmt) {
    (void)a; (void)b; (void)fmt;
    return "NOT_AVAILABLE";
}
const char *gadget_restore(void) { return "NOT_AVAILABLE"; }
#define main unused_main
#define clock_gettime fake_time
#define poll tick
#define ioctl rate
#define close close_mic
#define read input
#define write output
#include "../../app/src/main/c/bridge.c"
#undef main

static void exercise(struct audio_format fmt, enum direction mode, enum scenario test, const char *error) {
    expected = fmt;
    block = block_frames(fmt);
    direction = mode;
    scenario = test;
    elapsed = packets = packet_frames = mic_frames = activations = stops = resets = sent = 0;
    read_count = write_retries = feedback_sent = feedback_writes = 0;
    detached = sleeping = stalled = false;
    quit = 0;
    heartbeat = now_ms();
    int speaker = mode == MIC ? -1 : SPEAKER_FD;
    int mic = mode == SPEAKER ? -1 : MIC_FD;
    const char *result = stream(CARD, CTL_FD, speaker, &mic, fmt);
    if (error) {
        assert(result && !strcmp(result, error));
        if (test != NO_HEARTBEAT) {
            assert(!activations && !mic_frames);
            if (test == FULL_SPEED) assert(!packets);
            return;
        }
    } else assert(!result && detached);
    assert(sleeping && (mode == MIC ? !packets : packets > 1));
    if (test == PIPE_FULL) assert(write_retries == 12 && packets == read_count);
    if (test == FEEDBACK || test == NO_FEEDBACK) {
        assert(feedback_sent == 4 && feedback_writes == (test == FEEDBACK ? 3 : 1));
        assert(heartbeat >= 100300);
    }
    assert(activations == (mode != SPEAKER) && stops == activations && resets == activations);
    assert(stalled == (mode != SPEAKER) && mic_frames == (mode == SPEAKER ? 0 : 2 * block));
}

static void formats(void) {
    static const struct { int hz, frames, buffer; } rates[] = {
        {16000, 80, 640}, {24000, 120, 960}, {32000, 160, 1280},
        {44100, 220, 1760}, {48000, 240, 1920}, {88200, 441, 3528},
        {96000, 480, 3840}, {176400, 441, 7056}, {192000, 480, 7680},
    };
    struct audio_format fmt;
    for (size_t i = 0; i < sizeof(rates) / sizeof(rates[0]); i++) {
        for (int width = 2; width <= 4; width++) {
            char hz[12], bits[12];
            snprintf(hz, sizeof(hz), "%d", rates[i].hz);
            snprintf(bits, sizeof(bits), "%d", width * 8);
            assert(parse_format(hz, bits, &fmt));
            assert(fmt.rate == rates[i].hz && fmt.bytes == width);
            assert(block_frames(fmt) == rates[i].frames && buffer_frames(fmt) == rates[i].buffer);
            exercise(fmt, DUPLEX, NORMAL, NULL);
        }
    }
    const char *bad_rates[] = {"", "8000", "48001", "048000", "+48000", " 48000", "48000x", "9999999999"};
    const char *bad_bits[] = {"", "8", "3", "20", "024", "32 ", "16bit"};
    for (size_t i = 0; i < sizeof(bad_rates) / sizeof(bad_rates[0]); i++)
        assert(!parse_format(bad_rates[i], "16", &fmt));
    for (size_t i = 0; i < sizeof(bad_bits) / sizeof(bad_bits[0]); i++)
        assert(!parse_format("48000", bad_bits[i], &fmt));
    puts("PASS: 27 formats, strict arguments, block sizes, variable stereo packets and split mono writes");
}

int main(void) {
    formats();
    exercise((struct audio_format){192000, 4}, DUPLEX, PIPE_FULL, NULL);
    puts("PASS: temporary pipe saturation retains every packet while duplex remains responsive");
    exercise((struct audio_format){192000, 4}, SPEAKER, FEEDBACK, NULL);
    exercise((struct audio_format){44100, 3}, SPEAKER, NO_FEEDBACK, NULL);
    puts("PASS: limited UAC2 clock feedback and optional control fallback");
    exercise((struct audio_format){48000, 2}, DUPLEX, LEGACY, NULL);
    exercise((struct audio_format){48000, 2}, SPEAKER, NORMAL, NULL);
    exercise((struct audio_format){48000, 2}, DUPLEX, NO_HEARTBEAT, "TIMEOUT");
    exercise((struct audio_format){176400, 3}, MIC, NORMAL, NULL);
    exercise((struct audio_format){44100, 3}, DUPLEX, WRONG_RATE, "FORMAT");
    exercise((struct audio_format){96000, 3}, DUPLEX, FULL_SPEED, NULL);
    exercise((struct audio_format){96000, 4}, SPEAKER, FULL_SPEED, NULL);
    exercise((struct audio_format){96000, 4}, DUPLEX, FULL_SPEED, "USB_SPEED");
    exercise((struct audio_format){176400, 2}, MIC, FULL_SPEED, "USB_SPEED");
    puts("PASS: mic demand (rate and fallback), USB speed, rate mismatch, suspend, disconnect, heartbeat");
    return 0;
}
