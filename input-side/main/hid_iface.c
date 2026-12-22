#include "hid_iface.h"
#include <string.h>

#define KEY_ROLLOVER 0x01

static const mouse_layout_t BOOT_MOUSE = {.buttons = {0, 3}, .x = {8, 8}, .y = {16, 8}};

// 描述符裡有沒有提到鍵盤按鍵頁（Usage Page 0x07）
static bool has_key_page(const uint8_t *d, size_t len)
{
    for (size_t i = 0; i < len;) {
        if (d[i] == 0xFE) { if (i + 1 >= len) break; i += 3 + d[i + 1]; continue; }       // 長項目
        const size_t n = (d[i] & 3) == 3 ? 4 : d[i] & 3;
        if (i + n >= len) break;
        if ((d[i] & 0xFC) == 0x04 && n && d[i + 1] == 0x07 && (n < 2 || !d[i + 2])) return true;
        i += 1 + n;
    }
    return false;
}

bool hid_iface_boot_keyboard(hid_iface_t *f, const uint8_t *desc, size_t len)
{
    *f = (hid_iface_t){0};
    if (!desc || !len) {                                    // 讀不到描述符時，退回標準 8 byte Boot 鍵盤
        f->kbd = f->fixed = true;
        return true;
    }
    f->parsed = kbd_parse_descriptor(desc, len, &f->keymap);
    if (!f->parsed) {
        // 標稱 Boot 鍵盤但描述符裡完全沒有鍵盤按鍵（常見於雙介面鍵盤的多媒體／燈效／廠商附帶介面）：
        // 若其實是鼠標就照鼠標讀，否則不當成鍵盤，避免把 Report ID (0x01) 誤讀成左 Ctrl 常按
        f->keymap = (kbd_layout_t){0};
        f->mouse = mouse_parse_descriptor(desc, len, &f->layout);
        if (!f->mouse) f->layout = (mouse_layout_t){0};
        // 明明有鍵盤按鍵、只是排法看不懂：切 Boot 照標準 8 byte 讀，不然整把鍵盤沒反應
        if (!f->mouse && has_key_page(desc, len)) return f->kbd = f->fixed = true;
        return false;
    }
    f->kbd = true;
    // 帶 Report ID：照描述符讀，不切 Boot（見 hid_iface.h 的 2、3）；同一個介面有鼠標也一起用
    if (f->keymap.has_id) {
        f->mouse = mouse_parse_descriptor(desc, len, &f->layout) && f->layout.report_id;
        if (!f->mouse) f->layout = (mouse_layout_t){0};
        return false;
    }
    // 一般鍵盤：Boot 和報告格式一樣，切 Boot 最保險
    f->fixed = true;
    return true;
}

bool hid_iface_boot_mouse(hid_iface_t *f, const uint8_t *desc, size_t len)
{
    *f = (hid_iface_t){.mouse = true};
    if (desc && mouse_parse_descriptor(desc, len, &f->layout)) return false;
    f->layout = BOOT_MOUSE;                                // 看不懂描述符，改用 Boot 格式（側鍵不可用）
    return true;
}

bool hid_iface_other(hid_iface_t *f, const uint8_t *desc, size_t len, bool have_kbd, bool have_mouse)
{
    *f = (hid_iface_t){0};
    if (!desc) return false;
    f->kbd = !have_kbd && kbd_parse_descriptor(desc, len, &f->keymap);
    f->parsed = f->kbd;
    f->mouse = !have_mouse && mouse_parse_descriptor(desc, len, &f->layout);
    if (!f->kbd) f->keymap = (kbd_layout_t){0};
    if (!f->mouse) f->layout = (mouse_layout_t){0};
    return f->kbd || f->mouse;
}

bool hid_iface_input(const hid_iface_t *f, const uint8_t *d, size_t len, hid_state_t *s)
{
    if (f->kbd) {
        if (f->fixed && len == 8) {
            s->mods = d[0];
            if (d[2] != KEY_ROLLOVER) memcpy(s->keys, &d[2], 6);       // 按太多鍵時保留上一次狀態
        } else if (f->parsed) {
            kbd_decode(&f->keymap, d, len, &s->mods, s->keys);
        }
    }
    mouse_report_t r;
    if (!f->mouse || !mouse_decode(&f->layout, d, len, &r)) return false;
    s->buttons = r.buttons;
    s->dx += r.dx;
    s->dy += r.dy;
    s->wheel += r.wheel;
    return true;
}
