#include "gadget.h"

#include <ctype.h>
#include <dirent.h>
#include <errno.h>
#include <fcntl.h>
#include <stdio.h>
#include <string.h>
#include <sys/file.h>
#include <sys/stat.h>
#include <sys/vfs.h>
#include <unistd.h>

// Only the original gadget's UDC attribute is ever written. Do not remove a
// gadget root on Android: some GKI trees share dev_t between androidN devices.
#define OWN "phoneasaudio"
#define CONFIG OWN "/configs/c.1"
#define STRINGS OWN "/strings/0x409"
#define DESCRIPTION CONFIG "/strings/0x409/configuration"
#define FUNCTION OWN "/functions/uac2.audio"
#define LINK_PREFIX "audio+"
#define LINK_PATH CONFIG "/" LINK_PREFIX
#define PRODUCT "PhoneAsAudio"
#define UDC_DIR "/sys/class/udc"
#define CONFIGFS_MAGIC 0x62656570

static char controller[96], original[96], state_path[160];
static char saved_link[sizeof(CONFIG "/") + 255];
static bool locked;

static bool get(const char *path, char *value, size_t size) {
    int fd = open(path, O_RDONLY | O_CLOEXEC | O_NOFOLLOW);
    if (fd < 0) return false;
    ssize_t n = read(fd, value, size - 1);
    int error = errno;
    close(fd);
    if (n < 0 || (size_t)n >= size - 1) {
        errno = n < 0 ? error : EOVERFLOW;
        return false;
    }
    value[n] = 0;
    value[strcspn(value, "\r\n")] = 0;
    return true;
}

static bool put(const char *path, const char *value) {
    int fd = open(path, O_WRONLY | O_CLOEXEC | O_NOFOLLOW);
    size_t size = strlen(value);
    bool ok = fd >= 0 && write(fd, value, size) == (ssize_t)size;
    if (!ok) fprintf(stderr, "%s: %s\n", path, strerror(errno));
    if (fd >= 0) close(fd);
    return ok;
}

static bool dir(const char *path) {
    struct stat st;
    if (!mkdir(path, 0750)) return true;
    return errno == EEXIST && !lstat(path, &st) && S_ISDIR(st.st_mode);
}

static bool valid(const char *s) {
    if (!s[0] || s[0] == '.' || strlen(s) >= sizeof(controller)) return false;
    for (; *s; s++) if (!isalnum((unsigned char)*s) && !strchr("._-:", *s)) return false;
    return true;
}

static bool expected_children(const char *path, const char *only) {
    DIR *d = opendir(path);
    if (!d) return false;
    struct dirent *e;
    bool ok = true;
    while (true) {
        errno = 0;
        e = readdir(d);
        if (!e) { ok = !errno; break; }
        const char *s = e->d_name;
        if (!strcmp(s, ".") || !strcmp(s, "..") || (only && !strcmp(s, only))) continue;
        if (!only) { // The configuration may have one app-owned function link.
            if (!strcmp(s, "strings") || !strcmp(s, "MaxPower") || !strcmp(s, "bmAttributes")) continue;
            if (!saved_link[0] && !strncmp(s, LINK_PREFIX, sizeof(LINK_PREFIX) - 1)) {
                snprintf(saved_link, sizeof(saved_link), CONFIG "/%s", s);
                struct stat st;
                if (!lstat(saved_link, &st) && S_ISLNK(st.st_mode)) continue;
            }
        }
        ok = false;
        break;
    }
    closedir(d);
    return ok;
}

static bool is_ours(void) {
    char product[64];
    saved_link[0] = 0;
    return get(STRINGS "/product", product, sizeof(product)) && !strcmp(product, PRODUCT) &&
           expected_children(OWN "/functions", "uac2.audio") &&
           expected_children(OWN "/configs", "c.1") &&
           ((access(CONFIG, F_OK) != 0 && errno == ENOENT) || expected_children(CONFIG, NULL));
}

const char *gadget_init(void) {
    struct statfs fs;
    if (chdir("/config/usb_gadget") && chdir("/sys/kernel/config/usb_gadget")) return "CONFIGFS";
    if (statfs(".", &fs) || fs.f_type != CONFIGFS_MAGIC) return "CONFIGFS";
    // A process-scoped lock also excludes a second Android user/profile.
    int fd = open(".", O_RDONLY | O_DIRECTORY | O_CLOEXEC);
    if (fd < 0 || flock(fd, LOCK_EX | LOCK_NB)) return "BUSY";
    locked = true; // kept until exit, including during rollback
    return NULL;
}

static bool has_uac(const char *gadget) {
    char path[128];
    snprintf(path, sizeof(path), "%s/functions", gadget);
    DIR *d = opendir(path);
    if (!d) return false;
    struct dirent *e;
    bool found = false;
    while ((e = readdir(d))) if (!strncmp(e->d_name, "uac2.", 5)) found = true;
    closedir(d);
    return found;
}

const char *gadget_probe(bool *known_uac, bool *pending) {
    *known_uac = false;
    *pending = false;
    DIR *d = opendir(UDC_DIR);
    if (!d) return "UDC";
    struct dirent *e;
    int count = 0;
    while ((e = readdir(d))) {
        if (!valid(e->d_name)) continue;
        strcpy(controller, e->d_name);
        count++;
    }
    closedir(d);
    if (count != 1) return "UDC"; // never guess between ports
    snprintf(state_path, sizeof(state_path), UDC_DIR "/%s/state", controller);
    char value[256];
    if (!get(state_path, value, sizeof(value))) return "UDC";
    strcpy(original, "-");
    d = opendir(".");
    if (!d) return "CONFIGFS";
    const char *error = NULL;
    while ((e = readdir(d))) {
        if (!valid(e->d_name)) continue;
        *known_uac |= has_uac(e->d_name);
        char path[128];
        snprintf(path, sizeof(path), "%s/UDC", e->d_name);
        if (!get(path, value, sizeof(value))) { error = "CONFIGFS"; break; }
        if (!strcmp(e->d_name, OWN)) {
            if (!is_ours()) { error = "CONFLICT"; break; }
            *pending = value[0] || saved_link[0];
        } else if (!strcmp(value, controller)) {
            if (strcmp(original, "-") || !strcmp(e->d_name, "-")) { error = "CONFLICT"; break; }
            strcpy(original, e->d_name);
        }
    }
    closedir(d);
    return error;
}

static bool unbind(const char *path) {
    // A zero-length write is a no-op. AOSP kernels may also accept "none".
    return put(path, "\n") || put(path, "none");
}

const char *gadget_restore(void) {
    if (!locked) return NULL;
    if (access(OWN, F_OK)) return errno == ENOENT ? NULL : "RESTORE";
    if (!is_ours()) return "CONFLICT";
    char current[128], old[96], udc[96], extra;
    if (!get(OWN "/UDC", current, sizeof(current))) return "RESTORE";
    if (!saved_link[0]) return current[0] ? "CONFLICT" : NULL;
    if (sscanf(saved_link, LINK_PATH "%95[^+]+%95[^+]%c", old, udc, &extra) != 2 ||
        !valid(old) || !valid(udc) || !strcmp(old, OWN) || strcmp(udc, controller) ||
        (current[0] && strcmp(current, udc))) return "CONFLICT";
    if (current[0] && !unbind(OWN "/UDC")) return "RESTORE";
    if (strcmp(old, "-")) {
        char path[128];
        snprintf(path, sizeof(path), "%s/UDC", old);
        for (int i = 0; i < 4; i++) {
            if (!get(path, current, sizeof(current))) return "RESTORE";
            if (!strcmp(current, udc)) break;
            if (current[0]) return "RESTORE";
            if (put(path, udc)) break;
            usleep(150000);
        }
        if (!get(path, current, sizeof(current)) || strcmp(current, udc)) return "RESTORE";
    }
    if (unlink(saved_link) && errno != ENOENT) return "RESTORE";
    return NULL;
}

static bool optional(const char *path, const char *value) {
    return (access(path, F_OK) && errno == ENOENT) || put(path, value);
}

// Older kernels can omit, reject or clamp this USB request queue. Keep the
// legacy fallback on rejection, but make the effective tuning observable.
static void set_requests(int requests) {
    const char *path = FUNCTION "/req_number";
    char desired[12], actual[32];
    snprintf(desired, sizeof(desired), "%d", requests);
    if (access(path, F_OK) && errno == ENOENT) {
        fprintf(stderr, "UAC2: req_number unavailable (requested %d)\n", requests);
        return;
    }
    if (!put(path, desired) && requests > 8) (void)put(path, "8");
    if (!get(path, actual, sizeof(actual)) || !actual[0]) {
        fprintf(stderr, "UAC2: cannot verify req_number (requested %d)\n", requests);
    } else if (strcmp(desired, actual)) {
        fprintf(stderr, "UAC2: requested req_number=%d, using %s\n", requests, actual);
    }
}

const char *gadget_start(bool speaker, bool microphone, struct audio_format fmt) {
    if (!valid_format(fmt)) return "FORMAT";
    if (!locked || (!speaker && !microphone)) return "CONFIGFS";
    if (access(OWN, F_OK)) {
        if (mkdir(OWN, 0750) || !dir(STRINGS) || !put(STRINGS "/product", PRODUCT)) return "CREATE";
    }
    char value[256];
    if (!is_ours() || !get(OWN "/UDC", value, sizeof(value))) return "CONFLICT";
    if (value[0] || saved_link[0]) return "PENDING";
    // Hosts may cache endpoint layouts by serial. Keep the v1.0 serial for
    // its default format, and distinguish all other rate/depth combinations.
    char serial[32], rate[12], width[12];
    const int mode = (speaker ? 1 : 0) | (microphone ? 2 : 0);
    if (fmt.rate == 48000 && fmt.bytes == 2) snprintf(serial, sizeof(serial), "PAA000%d", mode);
    else snprintf(serial, sizeof(serial), "PAA%d%06d%d", mode, fmt.rate, fmt.bytes);
    snprintf(rate, sizeof(rate), "%d", fmt.rate);
    snprintf(width, sizeof(width), "%d", fmt.bytes);
    // Linux Foundation's audio gadget IDs and the IAD device class from g_audio.
    if (!put(OWN "/idVendor", "0x1d6b") || !put(OWN "/idProduct", "0x0101") ||
        !put(OWN "/bcdUSB", "0x0200") || !put(OWN "/bDeviceClass", "0xef") ||
        !put(OWN "/bDeviceSubClass", "2") || !put(OWN "/bDeviceProtocol", "1") ||
        !put(STRINGS "/manufacturer", PRODUCT) || !put(STRINGS "/serialnumber", serial) || !dir(CONFIG) ||
        !dir(CONFIG "/strings/0x409") || !put(DESCRIPTION, PRODUCT) ||
        !put(CONFIG "/MaxPower", "100")) return "CREATE";
    if (!dir(FUNCTION)) return "UAC2";
    // Queue USB descriptors before binding, not extra PCM in userspace.
    set_requests(fmt.requests);
    // ALSA capture = USB OUT; ALSA playback = USB IN. Do not advertise mixer
    // controls: u_audio reports their values but does not apply gain to samples.
    if (!put(FUNCTION "/c_chmask", speaker ? "3" : "0") ||
        !put(FUNCTION "/p_chmask", microphone ? "1" : "0") ||
        !put(FUNCTION "/c_ssize", width) || !put(FUNCTION "/p_ssize", width) ||
        !put(FUNCTION "/c_srate", rate) || !put(FUNCTION "/p_srate", rate) ||
        // At >96 kHz a packed stereo packet may need a 0.5 ms HS/SS interval.
        !optional(FUNCTION "/c_hs_bint", fmt.rate > 96000 ? "3" : "0") ||
        !optional(FUNCTION "/p_mute_present", "0") || !optional(FUNCTION "/c_mute_present", "0") ||
        !optional(FUNCTION "/p_volume_present", "0") || !optional(FUNCTION "/c_volume_present", "0") ||
        !optional(FUNCTION "/function_name", PRODUCT "\n")) return "FORMAT";
    // configfs resolves symlink targets against the caller's current directory.
    char base[256], target[320];
    if (!getcwd(base, sizeof(base))) return "CONFIGFS";
    snprintf(target, sizeof(target), "%s/" FUNCTION, base);
    // The ConfigFS link name doubles as an atomic, volatile recovery record.
    // Unlike USB strings, it is not sent to the host. '+' is excluded by valid().
    char old_path[128], link[256];
    snprintf(old_path, sizeof(old_path), "%s/UDC", original);
    bool bound = strcmp(original, "-") != 0;
    if (bound && (!get(old_path, value, sizeof(value)) || strcmp(value, controller))) return "BUSY";
    snprintf(link, sizeof(link), LINK_PATH "%s+%s", original, controller);
    if (symlink(target, link)) return "LINK";
    if (bound && !unbind(old_path)) return "UNBIND";
    if (!put(OWN "/UDC", controller)) return "BIND";
    return NULL;
}

enum usb_state gadget_state(void) {
    char value[128];
    if (!get(OWN "/UDC", value, sizeof(value)) || strcmp(value, controller) ||
        !get(state_path, value, sizeof(value))) return USB_LOST;
    if (!strcmp(value, "configured")) return USB_READY;
    if (!strcmp(value, "suspended")) return USB_SLEEP;
    if (!strcmp(value, "not attached")) return USB_DETACHED;
    return USB_WAITING;
}

bool gadget_full_speed(void) {
    char path[160], value[32];
    snprintf(path, sizeof(path), UDC_DIR "/%s/current_speed", controller);
    return get(path, value, sizeof(value)) && !strcmp(value, "full-speed");
}
