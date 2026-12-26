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
#include "fixture.h"

enum { SPEAKER_FD = 42, MIC_FD = 43, CTL_FD = 44, CARD = 5 };
enum direction { DUPLEX, SPEAKER, MIC };
enum scenario { NORMAL, LEGACY, NO_HEARTBEAT, WRONG_RATE, FULL_SPEED, PIPE_FULL, FEEDBACK, NO_FEEDBACK, BURST };
static enum direction direction;
static enum scenario scenario;
static struct audio_format expected;
static int block, elapsed, packets, packet_frames, mic_frames, activations, stops, resets, sent;
static bool detached, sleeping, stalled;
static int read_count, write_retries, feedback_sent, feedback_writes;

static void check_format(struct audio_format fmt) {
    assert(fmt.rate == expected.rate && fmt.bytes == expected.bytes);
    assert(fmt.block_frames == expected.block_frames && fmt.poll_ms == expected.poll_ms);
    assert(fmt.capture_periods == expected.capture_periods && fmt.playback_periods == expected.playback_periods);
    assert(fmt.requests == expected.requests && fmt.mic_blocks == expected.mic_blocks);
    assert(fmt.feedback_ppm == expected.feedback_ppm);
}

static int fake_time(clockid_t id, struct timespec *t) {
    assert(id == CLOCK_MONOTONIC);
    t->tv_sec = 100 + elapsed / 1000;
    t->tv_nsec = (elapsed % 1000) * 1000000L;
    return 0;
}

static int tick(struct pollfd *fds, nfds_t count, int ms) {
    assert(count == 1 && fds[0].fd == STDIN_FILENO);
    if (ms != 60) assert(ms == (scenario == PIPE_FULL && packets == 4 && write_retries ? 1 : expected.poll_ms));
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
        const int pitches[] = {1000000 + expected.feedback_ppm, 1000000 - expected.feedback_ppm, 1000000};
        assert(direction == SPEAKER && feedback_sent && expected.feedback_ppm && feedback_writes < 3);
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
    if (scenario == BURST) {
        if (!sent) { errno = EAGAIN; return -1; }
        if (n == 1) *(char *)data = 'M';
        else {
            assert(n == (size_t)(block * expected.bytes));
            memset(data, sent, n);
            sent = 0;
        }
        return n;
    }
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

int pcm_open(int card, bool capture, struct audio_format *fmt) {
    check_format(*fmt);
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
    assert(valid_format(fmt));
    expected = fmt;
    block = fmt.block_frames;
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
        assert(feedback_sent == 4 && feedback_writes == (!fmt.feedback_ppm ? 0 : test == FEEDBACK ? 3 : 1));
        assert(heartbeat >= 100300);
    }
    assert(activations == (mode != SPEAKER) && stops == activations && resets == activations);
    assert(stalled == (mode != SPEAKER) && mic_frames == (mode == SPEAKER ? 0 : 2 * block));
}

static void mic_queue(int blocks) {
    struct audio_format fmt = legacy_format(192000, 4);
    fmt.mic_blocks = blocks;
    expected = fmt;
    block = fmt.block_frames;
    scenario = BURST;
    struct mic_buffer m = {0};
    struct pipe_input in = {0};
    sent = 42;
    assert(receive(&in, &m, 0, fmt) && !m.frames && !sent); // mic off
    m.active = true;
    for (int i = 1; i <= blocks + 1; i++) {
        sent = i;
        assert(receive(&in, &m, i, fmt) && !sent && m.last_input == i);
        assert(m.frames == (i <= blocks ? i : blocks) * block);
    }
    int bytes = block * fmt.bytes;
    for (int i = 0; i < blocks * bytes; i++) assert(m.samples[i] == i / bytes + 2);
    consume(&m, 7, fmt.bytes); // overflow after a partial ALSA write
    sent = blocks + 2;
    assert(receive(&in, &m, 100, fmt) && m.frames == blocks * block - 7);
    for (int i = 0; i < m.frames * fmt.bytes; i++) assert(m.samples[i] == (i + 7 * fmt.bytes) / bytes + 3);
}

static void formats(void) {
    static const struct { int hz, frames, buffer; } rates[] = {
        {16000, 80, 640}, {24000, 120, 960}, {32000, 160, 1280},
        {44100, 220, 1760}, {48000, 240, 1920}, {88200, 441, 3528},
        {96000, 480, 3840}, {176400, 441, 7056}, {192000, 480, 7680},
    };
    for (size_t i = 0; i < sizeof(rates) / sizeof(rates[0]); i++) {
        for (int width = 2; width <= 4; width++) {
            expected = legacy_format(rates[i].hz, width);
            int fields[] = {rates[i].hz, width * 8, rates[i].frames, expected.capture_periods,
                            expected.playback_periods, expected.requests, expected.poll_ms, 4, 500};
            char text[9][12], *argv[11] = {"helper", "duplex"};
            for (int j = 0; j < 9; j++) {
                snprintf(text[j], sizeof(text[j]), "%d", fields[j]);
                argv[j + 2] = text[j];
            }
            struct audio_format fmt;
            assert(parse_args(11, argv, &fmt));
            check_format(fmt);
            assert(fmt.block_frames == rates[i].frames && fmt.block_frames * fmt.capture_periods == rates[i].buffer);
            exercise(fmt, DUPLEX, NORMAL, NULL);
        }
    }
    puts("PASS: 27 formats, block sizes, variable stereo packets and split mono writes");
}

static void arguments(void) {
    struct audio_format fmt;
    char *args[] = {"helper", "probe", "44100", "24", "45", "4", "16", "2", "2", "2", "0", "extra"};
    assert(parse_args(2, args, &fmt) && !parse_args(3, args, &fmt) && !parse_args(11, args, &fmt));
    args[1] = "restore";
    assert(parse_args(2, args, &fmt) && !parse_args(3, args, &fmt) && !parse_args(11, args, &fmt));
    args[1] = "other";
    assert(!parse_args(2, args, &fmt) && !parse_args(11, args, &fmt));
    args[1] = "speaker";
    for (int n = 0; n <= 12; n++) assert(parse_args(n, args, &fmt) == (n == 11));
    exercise(fmt, SPEAKER, FEEDBACK, NULL); // disabled: +/- still acknowledge heartbeats
    args[1] = "mic";
    assert(parse_args(11, args, &fmt));
    exercise(fmt, MIC, NORMAL, NULL);
    args[1] = "duplex";
    assert(parse_args(11, args, &fmt));
    for (int i = 2; i < 11; i++) {
        char *saved = args[i];
        char bad[32];
        char *patterns[] = {"0%s", "+%s", "-%s", " %s", "%s ", "%sx", "%s\n", "%s;", NULL};
        for (int j = 0; patterns[j]; j++) {
            snprintf(bad, sizeof(bad), patterns[j], saved);
            args[i] = bad;
            assert(!parse_args(11, args, &fmt));
        }
        args[i] = "";
        assert(!parse_args(11, args, &fmt));
        args[i] = "9999999999999999999999999999";
        assert(!parse_args(11, args, &fmt));
        args[i] = "0";
        assert(parse_args(11, args, &fmt) == (i == 10));
        args[i] = saved;
    }
    const struct { int index; char *value; } invalid[] = {
        {2, "44101"}, {2, "8000"}, {3, "8"}, {3, "20"}, {3, "25"},
        {4, "44"}, {4, "442"}, {5, "3"}, {5, "17"}, {6, "3"}, {6, "17"},
        {7, "1"}, {7, "65"}, {8, "3"}, {9, "1"}, {9, "33"}, {10, "1001"},
    };
    for (size_t i = 0; i < sizeof(invalid) / sizeof(invalid[0]); i++) {
        int k = invalid[i].index;
        char *saved = args[k];
        args[k] = invalid[i].value;
        assert(!parse_args(11, args, &fmt));
        args[k] = saved;
    }
    char *custom[] = {"helper", "duplex", "192000", "32", "192", "16", "9", "64", "5", "32", "1000"};
    assert(!parse_args(11, custom, &fmt)); // floor(9 / 2) = 4; playback is the shorter ring
    custom[6] = "10";
    assert(parse_args(11, custom, &fmt));
    assert(fmt.block_frames == 192 && fmt.capture_periods == 16 && fmt.playback_periods == 10);
    assert(fmt.requests == 64 && fmt.poll_ms == 5 && fmt.mic_blocks == 32 && fmt.feedback_ppm == 1000);
    exercise(fmt, DUPLEX, PIPE_FULL, NULL);
    exercise(fmt, SPEAKER, FEEDBACK, NULL);
    custom[4] = "481";
    assert(!parse_args(11, custom, &fmt));
    custom[4] = "480";
    custom[8] = "6";
    assert(!parse_args(11, custom, &fmt));
    custom[8] = "1";
    custom[10] = "1";
    assert(parse_args(11, custom, &fmt));
    exercise(fmt, SPEAKER, FEEDBACK, NULL); // -1 ppm is not an error sentinel
    puts("PASS: exact modes, strict canonical numbers, custom blocks, poll bounds and 0/1/1000 ppm");
}

int main(void) {
    formats();
    arguments();
    mic_queue(2);
    mic_queue(13);
    mic_queue(32);
    puts("PASS: bounded mic queue, inactive input, oldest block drop and partial ALSA writes");
    exercise(legacy_format(192000, 4), DUPLEX, PIPE_FULL, NULL);
    puts("PASS: temporary pipe saturation retains every packet while duplex remains responsive");
    exercise(legacy_format(192000, 4), SPEAKER, FEEDBACK, NULL);
    exercise(legacy_format(44100, 3), SPEAKER, NO_FEEDBACK, NULL);
    puts("PASS: limited UAC2 clock feedback and optional control fallback");
    exercise(legacy_format(48000, 2), DUPLEX, LEGACY, NULL);
    exercise(legacy_format(48000, 2), SPEAKER, NORMAL, NULL);
    exercise(legacy_format(48000, 2), DUPLEX, NO_HEARTBEAT, "TIMEOUT");
    exercise(legacy_format(176400, 3), MIC, NORMAL, NULL);
    exercise(legacy_format(44100, 3), DUPLEX, WRONG_RATE, "FORMAT");
    exercise(legacy_format(96000, 3), DUPLEX, FULL_SPEED, NULL);
    exercise(legacy_format(96000, 4), SPEAKER, FULL_SPEED, NULL);
    exercise(legacy_format(96000, 4), DUPLEX, FULL_SPEED, "USB_SPEED");
    exercise(legacy_format(176400, 2), MIC, FULL_SPEED, "USB_SPEED");
    puts("PASS: mic demand (rate and fallback), USB speed, rate mismatch, suspend, disconnect, heartbeat");
    return 0;
}
