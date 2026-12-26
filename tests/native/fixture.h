#ifndef PHONE_AUDIO_TEST_FIXTURE_H
#define PHONE_AUDIO_TEST_FIXTURE_H

#include <assert.h>
#include <stdarg.h>
#include <stdio.h>
#include "../../app/src/main/c/quality.h"

// Retain 1.3's geometry as regression test data, not as helper defaults.
static inline struct audio_format legacy_format(int rate, int bytes) {
    bool fast = rate > 96000;
    return (struct audio_format){
        .rate = rate, .bytes = bytes, .block_frames = rate / (fast ? 400 : 200),
        .capture_periods = fast ? 16 : 8, .playback_periods = fast ? 16 : 8,
        .requests = fast ? 32 : 16, .poll_ms = fast ? 2 : 3,
        .mic_blocks = 4, .feedback_ppm = 500,
    };
}

// Observe fallback reporting without redirecting stderr or touching files.
static char diagnostic[512];
static inline int record_diagnostic(FILE *out, const char *format, ...) {
    assert(out == stderr);
    va_list args;
    va_start(args, format);
    int n = vsnprintf(diagnostic, sizeof(diagnostic), format, args);
    va_end(args);
    fputs(diagnostic, out);
    return n;
}

#endif
