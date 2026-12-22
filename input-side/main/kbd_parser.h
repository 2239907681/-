// 不支援 Boot 協議的鍵盤（部分電競鍵盤、無線接收器）：從報告描述符找出按鍵在哪裡。6 鍵陣列和全鍵無衝的位元圖都認得。
#pragma once
#include <stdbool.h>
#include <stddef.h>
#include <stdint.h>

#define KBD_FIELDS 32

typedef struct {
    uint16_t bit;           // 在報告裡的位置（不含 Report ID）
    uint8_t id, count;
    int16_t usage;          // 位元圖：第一個位元的按鍵碼；陣列：加到數值上的偏移
    uint8_t array;          // 0 = 位元圖，1 = 每 8 位元一個按鍵碼，2 = 每 16 位元一個按鍵碼
} kbd_field_t;

typedef struct { kbd_field_t f[KBD_FIELDS]; uint8_t n; bool has_id; } kbd_layout_t;

bool kbd_parse_descriptor(const uint8_t *d, size_t len, kbd_layout_t *out);     // 回傳是不是真的鍵盤（有字母鍵）
// 報告裡沒有的部分（修飾鍵或按鍵在另一個 Report ID）保持原樣。回傳這份報告是不是鍵盤的
bool kbd_decode(const kbd_layout_t *m, const uint8_t *d, size_t len, uint8_t *mods, uint8_t keys[6]);
