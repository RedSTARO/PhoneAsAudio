#ifndef PHONE_AUDIO_GADGET_H
#define PHONE_AUDIO_GADGET_H

#include <stdbool.h>
#include "quality.h"

// All operations are confined to the helper process. NULL means success;
// other return values are error codes understood by the Android UI.
const char *gadget_init(void);
const char *gadget_probe(bool *known_uac, bool *pending);
const char *gadget_start(bool speaker, bool microphone, struct audio_format fmt);
const char *gadget_restore(void);

enum usb_state { USB_LOST, USB_WAITING, USB_READY, USB_SLEEP, USB_DETACHED };
enum usb_state gadget_state(void);
bool gadget_full_speed(void);

#endif
