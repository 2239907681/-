#include "usb_watch.h"
#include "kmlink.h"

#define GONE_MS   1500      // 這麼久沒有東西才算真的沒插（重新上電時會短暫沒有）
#define FIRST_MS  4000      // 設備數沒有變化這麼久還沒認到，就重試。Hub 一層層認約 2–3 秒
#define LATER_MS  10000
#define SLOW_MS   30000
#define PART_MAX  2         // 每個埠已經單獨試過 3 次，整座 Hub 只在閒置時重連，避免正常的設備在使用中斷線
#define BLIND_MAX 3         // 沒有識別失敗、只是沒看到鍵鼠（空的 Hub、別的設備）時試這麼多次就好，不然燈會一直閃

bool usb_watch(usb_watch_t *w, const usb_seen_t *s, uint32_t now, uint8_t *diag)
{
    const uint8_t have = s->kbd | s->mouse << 1;
    // 只有認到以前沒認到的、或用戶自己拔了東西，才重新計次數。以前一有變化就清零，而重新連接本身就會讓鍵盤消失再回來，
    // 結果一個設備一直識別失敗時，正常的鍵盤每 6 秒被斷開一次，沒有上限（2026-12-17）
    if (!w->cut && (s->ready < w->ready || (s->fails < w->fails && s->conn && have))) {
        // 枚舉失敗的設備拔出時 ready 不變，仍應讓下一個插入的設備有重試機會。
        w->tries = 0;
        w->best = have;
    }
    if (have & ~w->best) { w->tries = 0; w->best |= have; }
    w->cut = false;
    w->ready = s->ready;
    if (s->pending != w->pending || s->fails != w->fails) {
        w->pending = s->pending;
        w->fails = s->fails;
        w->since = now;
    }
    if (have != w->have) { w->have = have; w->since = now; }
    if (s->devices != w->devices) { w->devices = s->devices; w->since = now; }      // 還在一個個認，不要打斷
    if (s->conn) w->gone = now;

    const bool full = s->channels >= USB_CHANNELS, failed = s->devices > s->ready || s->fails || s->pending;
    if (s->over) { *diag = KMLINK_D_OVERCURRENT; w->since = now; return false; }    // 等限流開關或 Hub 通知解除
    if (have == 3) { *diag = KMLINK_D_OK; return false; }

    if (have) {
        bool working = s->pending && !s->fails && now - w->since < FIRST_MS;
        *diag = working ? KMLINK_D_TRYING : full ? KMLINK_D_FULL : failed ? KMLINK_D_FAILED : KMLINK_D_OK;
        if (!failed || !s->idle || w->tries >= PART_MAX || now - w->since < FIRST_MS) return false;
    } else {
        if (!s->conn) {
            w->since = now;
            if (now - w->gone < GONE_MS) { *diag = KMLINK_D_TRYING; return false; }
            w->tries = w->best = 0;
            *diag = KMLINK_D_NONE;
            return false;
        }
        *diag = !w->tries || (w->best && now - w->since < FIRST_MS) ? KMLINK_D_TRYING : full ? KMLINK_D_FULL : failed || !s->devices ? KMLINK_D_FAILED
              : s->ready == s->hubs ? KMLINK_D_HUB_ONLY : KMLINK_D_NOT_HID;
        if (s->devices && !failed && !full && w->tries >= BLIND_MAX) return false;
        if (now - w->since < (w->tries < 3 ? FIRST_MS : w->tries < 8 ? LATER_MS : SLOW_MS)) return false;
    }
    w->since = now;
    w->cut = true;
    if (w->tries < 255) w->tries++;
    return true;
}

bool usb_config_useful(const uint8_t *d, size_t len)
{
    for (size_t i = 0; i + 2 <= len && d[i] >= 2; i += d[i])
        if (d[i + 1] == 4 && d[i] >= 9 && i + 9 <= len && (d[i + 5] == 3 || d[i + 5] == 9)) return true;   // 介面描述符：3 = HID，9 = Hub
    return false;
}

void usb_config_trim(uint8_t *d, size_t len)
{
    uint8_t *hid = NULL;
    for (size_t i = 0; i + 2 <= len && d[i] >= 2 && i + d[i] <= len; i += d[i]) {
        if (d[i + 1] == 4) {
            hid = d[i] >= 9 && d[i + 5] == 3 ? d + i : NULL;
            if (hid) hid[4] = 0;
        }
        if (!hid || d[i + 1] != 5 || d[i] < 7) continue;
        // espressif/usb_host_hid 的 get_iface_ep_in() 每個介面只用第一個 IN，
        // 但 USBH claim 會為描述符列出的每個端點分配通道，包括其餘 IN 和鍵盤燈 OUT。
        if (!(d[i + 2] & 0x80) || hid[4]) { d[i + 1] = 0xFF; continue; }
        hid[4] = 1;
        if (!d[i + 6]) d[i + 6] = 10;
    }
}
