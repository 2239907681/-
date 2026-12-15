#include "usb_watch.h"
#include "kmlink.h"

#define GONE_MS   1500      // 這麼久沒有東西才算真的沒插（重新上電時會短暫沒有）
#define FIRST_MS  4000      // 設備數沒有變化這麼久還沒認到，就重試。Hub 一層層認約 2–3 秒
#define LATER_MS  10000
#define SLOW_MS   30000
#define PART_MAX  2         // 鍵盤、鼠標已經有一個能用時，重試會讓它斷一下，所以只試這麼多次

bool usb_watch(usb_watch_t *w, const usb_seen_t *s, uint32_t now, uint8_t *diag)
{
    const uint8_t have = s->kbd | s->mouse << 1;
    if (have != w->have) { w->have = have; w->tries = 0; w->since = now; }
    if (s->devices != w->devices) { w->devices = s->devices; w->since = now; }      // 還在一個個認，不要打斷
    if (s->conn) w->gone = now;

    const bool full = s->channels >= USB_CHANNELS, failed = s->devices > s->ready;
    if (have == 3) { *diag = KMLINK_D_OK; return false; }
    if (s->over) { *diag = KMLINK_D_OVERCURRENT; w->since = now; return false; }    // 限流開關自己會恢復

    if (have) {
        *diag = full ? KMLINK_D_FULL : failed ? KMLINK_D_FAILED : KMLINK_D_OK;
        if (full || !failed || !s->idle || w->tries >= PART_MAX || now - w->since < FIRST_MS) return false;
    } else {
        if (!s->conn) {
            w->since = now;
            if (now - w->gone < GONE_MS) { *diag = KMLINK_D_TRYING; return false; }
            w->tries = 0;
            *diag = KMLINK_D_NONE;
            return false;
        }
        *diag = !w->tries ? KMLINK_D_TRYING : full ? KMLINK_D_FULL : failed || !s->devices ? KMLINK_D_FAILED
              : s->ready == s->hubs ? KMLINK_D_HUB_ONLY : KMLINK_D_NOT_HID;
        if (now - w->since < (w->tries < 3 ? FIRST_MS : w->tries < 8 ? LATER_MS : SLOW_MS)) return false;
    }
    w->since = now;
    if (w->tries < 255) w->tries++;
    return true;
}
