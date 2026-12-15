// 每個 HID 介面要怎麼讀：用 Boot 格式還是照報告描述符，鍵盤、鼠標各算不算。純 C，可在電腦上測試。
//
// 無線接收器常見的三種寫法（2026-12-15 用戶反饋很多無線鍵鼠用不了）：
// 1. 鍵鼠套裝：介面 0 是 Boot 鍵盤，鼠標在另一個非 Boot 介面（和媒體鍵、電源鍵混在一起，帶 Report ID）
// 2. 鍵盤和鼠標在同一個介面，用 Report ID 分開：切成 Boot 協議後按規範只剩鍵盤，鼠標就沒了
// 3. 宣稱支援 Boot，卻不理會切換、照樣送帶 Report ID 的報告：照 8 byte 讀會把 ID 當成修飾鍵
#pragma once
#include <stdbool.h>
#include <stddef.h>
#include <stdint.h>
#include "kbd_parser.h"
#include "mouse_parser.h"

typedef struct {
    bool kbd, mouse;          // 這個介面提供的
    bool fixed;               // 鍵盤照 Boot 的 8 byte 格式讀
    bool parsed;              // keymap 可用（fixed 時當備用：收到的不是 8 byte 就改照描述符讀）
    kbd_layout_t keymap;
    mouse_layout_t layout;
} hid_iface_t;

typedef struct {
    uint8_t mods, keys[6], buttons;
    int32_t dx, dy, wheel;
} hid_state_t;

// Boot 鍵盤介面。回傳 true = 要切成 Boot 協議；false = 維持報告協議（照描述符讀）
bool hid_iface_boot_keyboard(hid_iface_t *f, const uint8_t *desc, size_t len);
// Boot 鼠標介面。回傳 true = 要切成 Boot 協議（看不懂描述符時）
bool hid_iface_boot_mouse(hid_iface_t *f, const uint8_t *desc, size_t len);
// 非 Boot 介面：have_kbd / have_mouse = 目前已經能用的（所有設備合計），已經有的那一種不再佔用 USB 通道。
// 回傳這個介面要不要開著
bool hid_iface_other(hid_iface_t *f, const uint8_t *desc, size_t len, bool have_kbd, bool have_mouse);
// 收到一份報告：更新 s 的按鍵，鼠標位移「加」進 s。回傳是不是鼠標報告
bool hid_iface_input(const hid_iface_t *f, const uint8_t *d, size_t len, hid_state_t *s);
