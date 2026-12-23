#include "gadget.h"
#include "pcm.h"

#include <dirent.h>
#include <errno.h>
#include <fcntl.h>
#include <poll.h>
#include <signal.h>
#include <sound/asound.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/ioctl.h>
#include <sys/resource.h>
#include <time.h>
#include <unistd.h>

// stdout: 'P' 'A' type length_hi length_lo + payload. PCM writes stay under
// PIPE_BUF. Keep a pending packet on EAGAIN rather than dropping its samples.
// stdin: K heartbeat/ack (+/- for small feedback trims), Q quit, M + mono block.
enum { STEREO_BYTES = MAX_MONO_BYTES * 2 };
_Static_assert(STEREO_BYTES + 5 <= 4096, "PCM packets must be atomic");
static volatile sig_atomic_t quit;
static int64_t heartbeat;

static int64_t now_ms(void) {
    struct timespec t;
    clock_gettime(CLOCK_MONOTONIC, &t);
    return (int64_t)t.tv_sec * 1000 + t.tv_nsec / 1000000;
}

static void stop(int sig) {
    (void)sig;
    quit = 1;
}

static bool send_packet(char kind, const void *data, size_t n) {
    uint8_t buf[5 + STEREO_BYTES] = {'P', 'A', kind, (uint8_t)(n >> 8), (uint8_t)n};
    if (n) memcpy(buf + 5, data, n);
    ssize_t len;
    do { len = write(STDOUT_FILENO, buf, n + 5); } while (len < 0 && errno == EINTR && !quit);
    if (len == -1 && errno == EAGAIN) {
        if (kind == 'A') return false;
        struct pollfd out = {.fd = STDOUT_FILENO, .events = POLLOUT};
        if (poll(&out, 1, 80) > 0) len = write(STDOUT_FILENO, buf, n + 5);
    }
    if (len != (ssize_t)(n + 5)) quit = 1;
    return !quit;
}

static void event(const char *message) {
    send_packet('S', message, strlen(message));
}

static bool nonblocking(int fd) {
    int flags = fcntl(fd, F_GETFL);
    return flags >= 0 && !fcntl(fd, F_SETFL, flags | O_NONBLOCK);
}

// Never grab a built-in phone sound device. Only a new, positively identified
// UAC2 control device can be the card registered by our bind.
static int find_card(int *control) {
    DIR *d = opendir("/dev/snd");
    if (!d) return -1;
    int card = -1;
    struct dirent *e;
    while ((e = readdir(d))) {
        char extra;
        int index;
        if (sscanf(e->d_name, "controlC%d%c", &index, &extra) != 1 || index < 0) continue;
        int fd = openat(dirfd(d), e->d_name, O_RDONLY | O_NONBLOCK | O_CLOEXEC | O_NOFOLLOW);
        if (fd < 0) continue;
        struct snd_ctl_card_info info = {0};
        if (!ioctl(fd, SNDRV_CTL_IOCTL_CARD_INFO, &info) &&
            (!strcmp((char *)info.driver, "UAC2_Gadget") || !strcmp((char *)info.name, "UAC2_Gadget"))) {
            if (card != -1) {
                close(fd);
                close(*control);
                *control = -1;
                card = -2;
                break;
            }
            *control = fd;
            card = index;
        } else close(fd);
    }
    closedir(d);
    return card;
}

// Older kernels don't have this control. For those, watch PCM consumption
// instead: the playback buffer was filled completely with zeroes at START.
static int host_rate(int fd) {
    struct snd_ctl_elem_value elem = {0};
    elem.id.iface = SNDRV_CTL_ELEM_IFACE_PCM;
    strcpy((char *)elem.id.name, "Playback Rate");
    if (ioctl(fd, SNDRV_CTL_IOCTL_ELEM_READ, &elem)) return errno == ENOENT ? -1 : -2;
    return (int)elem.value.integer.value[0];
}

// Standard u_audio feedback control on our own temporary UAC2 card, not
// the phone's sound card. Optional: some vendor kernels omit it. Asynchronous
// USB OUT needs to follow the sink clock, which can drift over a long session.
static void update_feedback(int control, int requested, int *current) {
    if (*current == -1 || *current == requested) return;
    struct snd_ctl_elem_value elem = {0};
    elem.id.iface = SNDRV_CTL_ELEM_IFACE_PCM;
    strcpy((char *)elem.id.name, "Capture Pitch 1000000");
    elem.value.integer.value[0] = 1000000 + requested;
    if (ioctl(control, SNDRV_CTL_IOCTL_ELEM_WRITE, &elem) < 0) {
        fprintf(stderr, "UAC2 feedback unavailable: %s\n", strerror(errno));
        *current = -1;
    } else *current = requested;
}

struct mic_buffer {
    uint8_t samples[4 * MAX_MONO_BYTES];
    int frames;
    int64_t last_input;
    int64_t last_write;
    bool active;
};

static void consume(struct mic_buffer *m, int frames, int width) {
    m->frames -= frames;
    memmove(m->samples, m->samples + frames * width, m->frames * width);
}

struct pipe_input {
    uint8_t msg[MAX_MONO_BYTES + 1];
    size_t have;
    int trim;
};

static bool receive(struct pipe_input *in, struct mic_buffer *m, int64_t now, struct audio_format fmt) {
    const int block = block_frames(fmt);
    const size_t bytes = block * fmt.bytes;
    for (int i = 0; i < 32; i++) {
        size_t need = in->have ? bytes + 1 - in->have : 1;
        ssize_t n = read(STDIN_FILENO, in->msg + in->have, need);
        if (!n) return false;
        if (n < 0) return errno == EAGAIN || errno == EINTR;
        in->have += n;
        if (in->msg[0] == 'K' || in->msg[0] == '+' || in->msg[0] == '-') {
            heartbeat = now;
            in->trim = in->msg[0] == '+' ? 500 : in->msg[0] == '-' ? -500 : 0;
        } else if (in->msg[0] == 'M') {
            if (in->have < bytes + 1) continue;
            if (m->active) {
                // Bound latency if the phone's capture clock outruns USB.
                if (m->frames > 3 * block) consume(m, block, fmt.bytes);
                memcpy(m->samples + m->frames * fmt.bytes, in->msg + 1, bytes);
                m->frames += block;
                m->last_input = now;
            }
        } else return false; // Q, EOF or invalid protocol
        in->have = 0;
    }
    return true;
}

static const char *stream(int card, int control, int capture, int *playback, struct audio_format fmt) {
    int64_t started = now_ms(), check = 0, detached = 0, next_ping = 0;
    const int block = block_frames(fmt);
    const int channels = (capture >= 0 ? 2 : 0) + (*playback >= 0 ? 1 : 0);
    const bool needs_high_speed = fmt.rate > 96000 || fmt.rate * fmt.bytes * channels > 900000;
    bool connected = false;
    enum usb_state state = USB_LOST;
    struct mic_buffer m = {0};
    struct pipe_input input = {0};
    int rate = 0, applied_trim = 0;
    static const uint8_t silence[MAX_MONO_BYTES];
    uint8_t samples[STEREO_BYTES];
    int pending = 0, sent_frames = 0, retries = 0;
    int64_t report = started;
    while (!quit) {
        int64_t now = now_ms();
        if (!receive(&input, &m, now, fmt)) break;
        if (now - heartbeat > 6000) return "TIMEOUT";
        if (now >= next_ping) {
            event("ALIVE");
            next_ping = now + 1000;
        }
        if (now >= check) {
            enum usb_state s = gadget_state();
            if (s == USB_LOST) return "LOST";
            if (s == USB_READY) connected = true;
            if (!connected && now - started > 120000) return "NO_HOST";
            if (s == USB_DETACHED && connected) {
                if (!detached) detached = now;
                if (now - detached >= 800) { event("UNPLUGGED"); break; }
            } else detached = 0;
            if (s != state) {
                if (s == USB_READY && needs_high_speed && gadget_full_speed()) return "USB_SPEED";
                state = s;
                pending = 0;
                input.trim = 0;
                event(state == USB_READY ? "UP" : state == USB_SLEEP ? "SLEEP" : "WAIT");
            }
            check = now + (state == USB_READY ? 40 : 100);
            if (*playback >= 0 && state == USB_READY) {
                int r = host_rate(control);
                if (r == -2) return "CONTROL";
                if (r > 0 && r != fmt.rate) return "FORMAT";
                rate = r;
            } else rate = 0;
        }
        if (m.active && (!rate || now - m.last_write > 180)) {
            event("MIC_OFF");
            m = (struct mic_buffer){0};
            close(*playback); // drop any unconsumed samples before the next session
            *playback = pcm_open(card, false, fmt);
            if (*playback < 0) return "PLAYBACK";
        }
        if (state == USB_READY && capture >= 0) {
            update_feedback(control, input.trim, &applied_trim);
            for (int i = 0; i < 8 && !quit; i++) {
                if (!pending) pending = pcm_read(capture, samples, block, fmt);
                if (pending < 0) return "CAPTURE";
                if (!pending) break;
                if (!send_packet('A', samples, pending * 2 * fmt.bytes)) {
                    retries++;
                    break; // Leave remaining frames in ALSA. Keep servicing mic and STOP.
                }
                sent_frames += pending;
                bool short_read = pending < block;
                pending = 0;
                if (short_read) break;
            }
            if (now - report >= 5000) {
                if (sent_frames || retries) fprintf(stderr,
                    "USB OUT: %d frames in %lld ms, nominal=%d Hz, pipeRetries=%d\n",
                    sent_frames, (long long)(now - report), fmt.rate, retries);
                report = now;
                sent_frames = retries = 0;
            }
        }
        if (state == USB_READY && *playback >= 0 && rate) {
            // Let AudioRecord deliver complete blocks. Only fill with silence
            // while waiting for the app, not between its normal writes.
            for (int i = 0; i < 4; i++) {
                if (!m.frames && now - m.last_input < 16) break;
                int n = pcm_write(*playback, m.frames ? m.samples : silence,
                                  m.frames ? m.frames : block, fmt);
                if (n < 0) return "PLAYBACK";
                if (!n) break;
                if (m.frames) consume(&m, n, fmt.bytes);
                m.last_write = now;
                if (!m.active) {
                    m.active = true;
                    event("MIC_ON");
                }
            }
        }
        struct pollfd in = {.fd = STDIN_FILENO, .events = POLLIN};
        int interval = pending ? 1 : (fmt.rate > 96000 ? 2 : 3);
        if (poll(&in, 1, state == USB_READY ? interval : 60) < 0 && errno != EINTR) return "PIPE";
    }
    return NULL;
}

static const char *run_audio(bool speaker, bool microphone, struct audio_format fmt) {
    // Only tune this process and its own anonymous pipe, never system/IRQ threads.
    (void)setpriority(PRIO_PROCESS, 0, -10);
#ifdef F_SETPIPE_SZ
    if (speaker) {
        int size = fcntl(STDOUT_FILENO, F_GETPIPE_SZ);
        int target = fmt.rate * fmt.bytes * 2 / 8; // ~125 ms, up to 256 KiB after rounding
        if (size > 0 && size < target) (void)fcntl(STDOUT_FILENO, F_SETPIPE_SZ, target);
    }
#endif
    int control = -1, capture = -1, playback = -1, card = -1;
    if (find_card(&control) != -1) {
        if (control >= 0) close(control);
        return "EXISTING";
    }
    const char *error = gadget_start(speaker, microphone, fmt);
    if (error) return error;
    for (int i = 0; i < 80 && !quit; i++) {
        if (card == -1) card = find_card(&control);
        if (card == -2) break;
        if (card >= 0) {
            if (speaker && capture < 0) capture = pcm_open(card, true, fmt);
            if (microphone && playback < 0) playback = pcm_open(card, false, fmt);
            if ((!speaker || capture >= 0) && (!microphone || playback >= 0)) break;
            if (errno != ENOENT && errno != EACCES) break;
        }
        usleep(25000); // ueventd may publish the device nodes after UDC binding
    }
    if (card < 0) error = "CARD";
    else if (speaker && capture < 0) error = "CAPTURE";
    else if (microphone && playback < 0) error = "PLAYBACK";
    else error = stream(card, control, capture, &playback, fmt);
    // snd_card_free may wait synchronously until all handles are closed.
    if (capture >= 0) close(capture);
    if (playback >= 0) close(playback);
    if (control >= 0) close(control);
    return error;
}

static bool parse_format(const char *rate, const char *depth, struct audio_format *fmt) {
    // Accept only the canonical numeric arguments that AudioQuality can supply.
    if (strlen(rate) > 6 || strspn(rate, "0123456789") != strlen(rate) || rate[0] == '0') return false;
    fmt->rate = atoi(rate);
    fmt->bytes = !strcmp(depth, "16") ? 2 : !strcmp(depth, "24") ? 3 : !strcmp(depth, "32") ? 4 : 0;
    return valid_format(*fmt);
}

static const char *run(const char *mode, struct audio_format fmt) {
    if (geteuid() != 0) return "ROOT";
    event("ROOT");
    // A stale su prompt must never switch USB after cancellation or app death.
    struct pollfd in = {.fd = STDIN_FILENO, .events = POLLIN};
    char ack;
    if (poll(&in, 1, 5000) <= 0 || read(STDIN_FILENO, &ack, 1) != 1 || ack != 'K') return "PIPE";
    heartbeat = now_ms();
    const char *error = gadget_init();
    if (error) return error;
    bool known, pending;
    error = gadget_probe(&known, &pending);
    if (error) return error;
    if (!strcmp(mode, "probe")) {
        event(pending ? "PENDING" : known ? "SUPPORTED" : "UNKNOWN");
        return NULL;
    }
    if (!strcmp(mode, "restore")) {
        if (pending) return gadget_restore();
        event("CLEAN");
        return NULL;
    }
    if (pending) return "PENDING";
    bool speaker = !strcmp(mode, "duplex") || !strcmp(mode, "speaker");
    bool microphone = !strcmp(mode, "duplex") || !strcmp(mode, "mic");
    if (quit || (!speaker && !microphone)) return "PIPE";
    error = run_audio(speaker, microphone, fmt);
    const char *cleanup = gadget_restore();
    return cleanup ? cleanup : error;
}

int main(int argc, char **argv) {
    signal(SIGPIPE, SIG_IGN);
    signal(SIGHUP, stop);
    signal(SIGINT, stop);
    signal(SIGTERM, stop);
    if (argc < 2 || !nonblocking(STDIN_FILENO) || !nonblocking(STDOUT_FILENO)) return 2;
    struct audio_format fmt = {0};
    bool admin = !strcmp(argv[1], "probe") || !strcmp(argv[1], "restore");
    bool valid = admin ? argc == 2 : argc == 4 && parse_format(argv[2], argv[3], &fmt);
    const char *error = valid ? run(argv[1], fmt) : "FORMAT";
    if (error) send_packet('E', error, strlen(error));
    else event("DONE");
    return error ? 1 : 0;
}
