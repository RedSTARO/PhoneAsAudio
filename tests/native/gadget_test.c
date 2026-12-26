// In-memory configfs. Include the production source under syscall hooks so even
// absolute paths (configfs mount and UDC state) never reach the host kernel.
#include <dirent.h>
#include <errno.h>
#include <fcntl.h>
#include <stdbool.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/file.h>
#include <sys/stat.h>
#include <sys/vfs.h>
#include <unistd.h>
#include "fixture.h"

#define CHECK(expr) do { if (!(expr)) { \
    fprintf(stderr, "%s:%d: %s\n", __func__, __LINE__, #expr); exit(1); \
} } while (0)
#define EXPECT_ERROR(call, error) do { \
    const char *result = (call); CHECK(result && !strcmp(result, error)); \
} while (0)
#define PORT "mock.udc0"
#define OLD "g1/UDC"
#define NEW "phoneasaudio/UDC"
#define REQUESTS "phoneasaudio/functions/uac2.audio/req_number"
#define LINK "phoneasaudio/configs/c.1/audio+g1+" PORT
#define IDLE_LINK "phoneasaudio/configs/c.1/audio+-+" PORT

static struct node { char path[160], text[256]; bool dir; } fs[64];
static int count, mutations;
static bool busy, fail_link;
static enum { UNLIMITED, REJECT, CLAMP } request_limit;
static const char *fail_read, *fail_write, *fail_access;

static int lookup(const char *path) {
    for (int i = 0; i < count; i++) if (!strcmp(fs[i].path, path)) return i;
    errno = ENOENT;
    return -1;
}

static int add(const char *path, const char *text) {
    CHECK(count < (int)(sizeof(fs) / sizeof(fs[0])) && lookup(path) < 0);
    struct node *n = &fs[count];
    CHECK(strlen(path) < sizeof(n->path) && (!text || strlen(text) < sizeof(n->text)));
    strcpy(n->path, path);
    n->dir = !text;
    if (text) strcpy(n->text, text);
    return count++;
}

static char *value(const char *path) {
    int fd = lookup(path);
    CHECK(fd >= 0 && !fs[fd].dir);
    return fs[fd].text;
}

static int fake_open(const char *path, int flags) {
    int fd = lookup(path);
    if ((flags & O_ACCMODE) != O_RDONLY) {
        mutations++;
        CHECK(!strcmp(path, OLD) || !strncmp(path, "phoneasaudio/", strlen("phoneasaudio/")));
        // Configfs provides writable attributes when their directory is created.
        if (fd < 0) fd = add(path, "");
    }
    return fd;
}

static int fake_access(const char *path) {
    if (fail_access && !strcmp(path, fail_access)) { errno = EACCES; return -1; }
    return lookup(path) < 0 ? -1 : 0;
}

static ssize_t fake_read(int fd, char *buf, size_t size) {
    if (fail_read && !strcmp(fs[fd].path, fail_read)) { errno = EIO; return -1; }
    size_t n = strlen(fs[fd].text);
    if (n > size) n = size;
    memcpy(buf, fs[fd].text, n);
    return n;
}

static ssize_t fake_write(int fd, const char *s, size_t size) {
    mutations++;
    const char *path = fs[fd].path;
    CHECK(size && size == strlen(s) && size < sizeof(fs[fd].text));
    if (fail_write && !strcmp(path, fail_write)) { errno = EBUSY; return -1; }
    if (!strcmp(path, REQUESTS) && atoi(s) > 8) {
        if (request_limit == REJECT) { errno = EINVAL; return -1; }
        if (request_limit == CLAMP) s = "8";
    }
    if (!strcmp(path, OLD) || !strcmp(path, NEW)) {
        bool old = !strcmp(path, OLD);
        if (!strcmp(s, "\n") || !strcmp(s, "none")) {
            if (old) CHECK(lookup(LINK) >= 0); // journal before disconnect
            s = "";
        } else {
            CHECK(!strcmp(s, PORT) && !*value(old ? NEW : OLD)); // exclusive bind
        }
    }
    strcpy(fs[fd].text, s);
    return size;
}

struct cursor { char prefix[160]; int next; struct dirent entry; };

static DIR *fake_opendir(const char *path) {
    if (lookup(path) < 0) return NULL;
    struct cursor *c = calloc(1, sizeof(*c));
    CHECK(c);
    if (strcmp(path, ".")) snprintf(c->prefix, sizeof(c->prefix), "%s/", path);
    return (DIR *)c;
}

static struct dirent *fake_readdir(DIR *dir) {
    struct cursor *c = (struct cursor *)dir;
    size_t n = strlen(c->prefix);
    while (c->next < count) {
        const char *path = fs[c->next++].path;
        if (strncmp(path, c->prefix, n) || !path[n] || strchr(path + n, '/')) continue;
        strcpy(c->entry.d_name, path + n);
        return &c->entry;
    }
    return NULL;
}

static int fake_mkdir(const char *path) {
    mutations++;
    if (lookup(path) >= 0) { errno = EEXIST; return -1; }
    add(path, NULL);
    if (!strcmp(path, "phoneasaudio")) {
        add(NEW, "");
        add("phoneasaudio/functions", NULL);
        add("phoneasaudio/configs", NULL);
    }
    return 0;
}

static int fake_unlink(const char *path) {
    mutations++;
    int fd = lookup(path);
    if (fd < 0) return -1;
    fs[fd].path[0] = 0;
    return 0;
}

static int fake_symlink(const char *target, const char *path) {
    mutations++;
    if (fail_link) { errno = EBUSY; return -1; }
    add(path, target);
    return 0;
}

static int fake_lstat(const char *path, struct stat *st) {
    int fd = lookup(path);
    if (fd < 0) return -1;
    st->st_mode = fs[fd].dir ? S_IFDIR : fs[fd].text[0] == '/' ? S_IFLNK : S_IFREG;
    return 0;
}

#define chdir(path) strcmp(path, "/config/usb_gadget")
#define statfs(path, p) ((p)->f_type = 0x62656570, 0)
#define flock(fd, flags) (busy || (flags) != (LOCK_EX | LOCK_NB) ? -1 : 0)
#define open fake_open
#define read fake_read
#define write fake_write
#define close(fd) ((void)0)
#define opendir fake_opendir
#define readdir fake_readdir
#define closedir(d) free(d)
#define mkdir(path, mode) fake_mkdir(path)
#define access(path, mode) fake_access(path)
#define lstat fake_lstat
#define getcwd(buf, size) strcpy(buf, "/mock")
#define symlink fake_symlink
#define unlink fake_unlink
#define usleep(delay) ((void)0)
#define fprintf record_diagnostic
#include "../../app/src/main/c/gadget.c"
#undef fprintf

static struct audio_format default_fmt;

static void probe(const char *error, bool known, bool pending) {
    int before = mutations;
    bool k, p;
    const char *result = gadget_probe(&k, &p);
    CHECK(mutations == before);
    if (error) CHECK(result && !strcmp(result, error));
    else CHECK(!result && k == known && p == pending);
}

static void setup(void) {
    count = mutations = 0;
    fail_link = false;
    default_fmt = legacy_format(48000, 2);
    request_limit = UNLIMITED;
    fail_read = fail_write = fail_access = NULL;
    add(".", NULL);
    add(UDC_DIR, NULL);
    add(UDC_DIR "/" PORT, NULL);
    add(UDC_DIR "/" PORT "/state", "configured\n");
    add("g1", NULL);
    add("g1/functions", NULL);
    add(OLD, PORT);
    CHECK(!gadget_init());
    probe(NULL, false, false);
    CHECK(!mutations);
}

static void restored(const char *prior) {
    CHECK(!gadget_restore());
    CHECK(!strcmp(value(OLD), prior) && !*value(NEW));
    CHECK(lookup(LINK) < 0 && lookup(IDLE_LINK) < 0 && !strcmp(value(DESCRIPTION), PRODUCT));
    int before = mutations;
    CHECK(!gadget_restore() && before == mutations); // idempotent cleanup
    probe(NULL, true, false);
}

static void direction(int mode, struct audio_format fmt) {
    bool speaker = mode & 1, mic = mode & 2;
    char rate[12], width[12], requests[12];
    snprintf(rate, sizeof(rate), "%d", fmt.rate);
    snprintf(width, sizeof(width), "%d", fmt.bytes);
    snprintf(requests, sizeof(requests), "%d", fmt.requests);
    CHECK(!gadget_start(speaker, mic, fmt));
    CHECK(!strcmp(value(FUNCTION "/c_chmask"), speaker ? "3" : "0"));
    CHECK(!strcmp(value(FUNCTION "/p_chmask"), mic ? "1" : "0"));
    CHECK(!strcmp(value(FUNCTION "/c_srate"), rate));
    CHECK(!strcmp(value(FUNCTION "/p_srate"), rate));
    CHECK(!strcmp(value(FUNCTION "/c_ssize"), width));
    CHECK(!strcmp(value(FUNCTION "/p_ssize"), width));
    CHECK(!strcmp(value(FUNCTION "/c_hs_bint"), fmt.rate > 96000 ? "3" : "0"));
    CHECK(!strcmp(value(REQUESTS), requests));
    CHECK(!strcmp(value(LINK), "/mock/" FUNCTION));
    CHECK(!*value(OLD) && !strcmp(value(NEW), PORT));
    CHECK(!strcmp(value(DESCRIPTION), PRODUCT) && gadget_state() == USB_READY);
}

static void directions(void) {
    static const int rates[] = {16000, 24000, 32000, 44100, 48000, 88200, 96000, 176400, 192000};
    static const char *const legacy[] = {NULL, "PAA0001", "PAA0002", "PAA0003"};
    enum { RATE_COUNT = sizeof(rates) / sizeof(rates[0]) };
    char serials[RATE_COUNT * 3 * 3][32];
    int used = 0;
    for (int i = 0; i < RATE_COUNT; i++) {
        setup();
        add(FUNCTION "/c_hs_bint", ""); // optional attribute on newer kernels
        add(FUNCTION "/req_number", "2");
        for (int bytes = 2; bytes <= 4; bytes++) {
            for (int mode = 3; mode; --mode) {
                direction(mode, legacy_format(rates[i], bytes));
                const char *serial = value(STRINGS "/serialnumber");
                CHECK(*serial && strlen(serial) < sizeof(serials[0]));
                if (rates[i] == 48000 && bytes == 2) CHECK(!strcmp(serial, legacy[mode]));
                for (int j = 0; j < used; j++) CHECK(strcmp(serial, serials[j]));
                strcpy(serials[used++], serial);
                restored(PORT);
            }
        }
    }
    *value(OLD) = 0;
    probe(NULL, true, false);
    CHECK(!gadget_start(true, true, default_fmt));
    CHECK(!strcmp(value(FUNCTION "/c_hs_bint"), "0")); // reset after 192 kHz
    CHECK(!strcmp(value(FUNCTION "/req_number"), "16"));
    CHECK(!strcmp(value(IDLE_LINK), "/mock/" FUNCTION));
    CHECK(!gadget_full_speed());
    int speed = add(UDC_DIR "/" PORT "/current_speed", "full-speed\n");
    CHECK(gadget_full_speed());
    strcpy(fs[speed].text, "high-speed\n");
    CHECK(!gadget_full_speed());
    restored("");
    puts("PASS: read-only probe, 27 formats x 3 modes, unique serials, USB speed, bound and idle UDC restore");
}

static void requests(void) {
    setup();
    struct audio_format fmt = default_fmt;
    fmt.requests = 65;
    EXPECT_ERROR(gadget_start(true, true, fmt), "FORMAT");
    CHECK(!mutations);
    fmt.requests = 27;
    CHECK(!gadget_start(true, true, fmt));
    CHECK(strstr(diagnostic, "req_number unavailable") && strstr(diagnostic, "27"));
    restored(PORT);
    add(REQUESTS, "2");
    add(FUNCTION "/c_hs_bint", "");
    direction(3, fmt);
    restored(PORT);
    fmt.requests = 2;
    direction(2, fmt);
    restored(PORT);
    fmt.requests = 64;
    direction(1, fmt);
    restored(PORT);
    for (request_limit = REJECT; request_limit <= CLAMP; request_limit++) {
        diagnostic[0] = 0;
        CHECK(!gadget_start(true, false, fmt));
        CHECK(!strcmp(value(REQUESTS), "8"));
        CHECK(strstr(diagnostic, "req_number=64") && strstr(diagnostic, "using 8"));
        restored(PORT);
    }
    request_limit = UNLIMITED;
    fail_write = REQUESTS;
    fmt.requests = 3;
    CHECK(!gadget_start(true, false, fmt));
    CHECK(strstr(diagnostic, "req_number=3") && strstr(diagnostic, "using 8"));
    restored(PORT);
    fail_write = NULL;
    fail_read = REQUESTS;
    CHECK(!gadget_start(true, false, fmt));
    CHECK(strstr(diagnostic, "cannot verify req_number") && strstr(diagnostic, "3"));
    restored(PORT);
    puts("PASS: custom USB requests, missing/rejected/clamped attributes and readback diagnostics");
}

static void failures(void) {
    setup();
    EXPECT_ERROR(gadget_start(true, true, legacy_format(48001, 2)), "FORMAT");
    EXPECT_ERROR(gadget_start(true, true, legacy_format(48000, 5)), "FORMAT");
    CHECK(!mutations);
    fprintf(stderr, "Injecting EBUSY below: format, journal, unbind, bind and rollback\n");
    fail_write = DESCRIPTION;
    EXPECT_ERROR(gadget_start(true, true, default_fmt), "CREATE");
    CHECK(lookup(LINK) < 0);
    CHECK(!strcmp(value(OLD), PORT) && !*value(NEW));
    CHECK(!gadget_restore());

    fail_write = FUNCTION "/p_srate";
    EXPECT_ERROR(gadget_start(true, true, legacy_format(192000, 3)), "FORMAT");
    CHECK(lookup(LINK) < 0 && !strcmp(value(OLD), PORT) && !*value(NEW));
    restored(PORT);

    fail_write = NULL;
    fail_link = true;
    EXPECT_ERROR(gadget_start(true, true, default_fmt), "LINK");
    CHECK(lookup(LINK) < 0 && !strcmp(value(OLD), PORT));
    CHECK(!gadget_restore());
    fail_link = false;

    fail_write = OLD;
    EXPECT_ERROR(gadget_start(true, true, default_fmt), "UNBIND");
    CHECK(!strcmp(value(OLD), PORT) && !*value(NEW));
    restored(PORT);

    fail_write = NEW;
    EXPECT_ERROR(gadget_start(true, true, default_fmt), "BIND");
    CHECK(!*value(OLD) && !*value(NEW) && lookup(LINK) >= 0);
    fail_write = NULL;
    restored(PORT);

    CHECK(!gadget_start(true, true, default_fmt));
    fail_write = OLD;
    EXPECT_ERROR(gadget_restore(), "RESTORE");
    CHECK(!*value(OLD) && !*value(NEW) && lookup(LINK) >= 0);
    fail_write = NULL;
    fail_access = OWN;
    EXPECT_ERROR(gadget_restore(), "RESTORE");
    fail_access = NULL;
    fail_read = NEW;
    probe("CONFIGFS", false, false);
    EXPECT_ERROR(gadget_restore(), "RESTORE");
    fail_read = NULL;
    probe(NULL, true, true);
    restored(PORT);
    puts("PASS: journal/bind errors, failed rollback keeps journal for retry");
}

static void conflicts(void) {
    setup();
    busy = true;
    EXPECT_ERROR(gadget_init(), "BUSY");
    busy = false;
    add(UDC_DIR "/second", NULL);
    probe("UDC", false, false);
    setup();
    add("g2", NULL);
    add("g2/UDC", PORT);
    probe("CONFLICT", false, false);
    setup();
    strcpy(value(OLD), "changed");
    EXPECT_ERROR(gadget_start(true, false, default_fmt), "BUSY");
    CHECK(lookup(LINK) < 0);
    CHECK(!gadget_restore() && !strcmp(value(OLD), "changed"));
    add(OWN "/functions/ffs.adb", NULL);
    probe("CONFLICT", false, false);
    EXPECT_ERROR(gadget_restore(), "CONFLICT");
    puts("PASS: busy lock, ambiguous UDC, competing owners, foreign function");
}

static void interrupted(void) {
    setup();
    CHECK(!gadget_start(true, true, legacy_format(44100, 3)));
    // A new probe sees no original owner: recovery must use the saved one.
    probe(NULL, true, true);
    int before = mutations;
    int fd = lookup(LINK);
    CHECK(fd >= 0);
    strcpy(fs[fd].path, LINK_PATH "..+" PORT);
    EXPECT_ERROR(gadget_restore(), "CONFLICT");
    strcpy(fs[fd].path, LINK_PATH "g1+other");
    EXPECT_ERROR(gadget_restore(), "CONFLICT");
    strcpy(fs[fd].path, LINK_PATH "g1+" PORT "+extra");
    EXPECT_ERROR(gadget_restore(), "CONFLICT");
    strcpy(fs[fd].path, LINK);
    CHECK(before == mutations && !strcmp(value(NEW), PORT));
    restored(PORT);
    puts("PASS: reject malformed/foreign journals and recover interrupted transaction");
}

int main(void) {
    directions();
    requests();
    failures();
    conflicts();
    interrupted();
    return 0;
}
