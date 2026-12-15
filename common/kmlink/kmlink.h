// S3-A（讀鍵鼠）-> S3-B（觸控）的 UART 協議，兩塊板共用。
//
// 每一幀都是「完整狀態」，不是增量事件：
//   - 鼠標位移送的是累加值，接收端自己相減，丟一幀不會丟位移
//   - 沒有變化時也每 KMLINK_KEEPALIVE_MS 送一次，接收端可偵測斷線並鬆開所有按鍵
#pragma once
#include <stdbool.h>
#include <stddef.h>
#include <stdint.h>

#define KMLINK_BAUD          2000000
#define KMLINK_KEEPALIVE_MS  10
#define KMLINK_TIMEOUT_MS    50      // 接收端超過這個時間沒收到有效幀 = 斷線
#define KMLINK_FRAME_LEN     22

typedef struct {
    uint8_t session;    // 發送端每次開機隨機；改變時接收端要重設位移基準
    uint8_t seq;
    uint8_t mods;       // HID 修飾鍵（bit0 左Ctrl, bit1 左Shift, bit2 左Alt ...）
    uint8_t keys[6];    // HID usage，0 = 空
    uint8_t buttons;    // bit0 左 bit1 右 bit2 中 bit3 後退 bit4 前進
    uint16_t x, y;      // 位移累加值（溢位回繞）
    uint16_t wheel;     // 滾輪累加值
    uint8_t flags;      // KMLINK_F_*
    uint8_t diag;       // KMLINK_D_*：S3-A 的 USB 口現在怎麼了（2026-12-15 起；舊版 S3-A、電腦程式為 0）
} kmlink_state_t;

#define KMLINK_F_KEYBOARD  0x01      // 鍵盤已連接
#define KMLINK_F_MOUSE     0x02      // 鼠標已連接
#define KMLINK_F_ERR_SHIFT 2         // 高 6 位：S3-A 的 USB 傳輸錯誤次數（回繞計數，診斷用；舊版 S3-A 為 0）

// 沒偵測到鍵盤或鼠標的原因。S3-B 原樣交給 APP（PING 回覆）和網頁，兩邊的文字要一起改
enum {
    KMLINK_D_UNKNOWN,       // 舊版 S3-A，不會說
    KMLINK_D_NONE,          // USB 口上什麼都沒有：沒插、沒有電、轉接頭不通
    KMLINK_D_TRYING,        // 正在認
    KMLINK_D_FAILED,        // 有設備但識別失敗，會一直自動重試
    KMLINK_D_HUB_ONLY,      // 只認到 Hub
    KMLINK_D_NOT_HID,       // 認到設備，但不是鍵盤或鼠標
    KMLINK_D_FULL,          // USB 通道用完
    KMLINK_D_OVERCURRENT,   // 過流（一體板）
    KMLINK_D_OK,
};

void kmlink_encode(const kmlink_state_t *s, uint8_t out[KMLINK_FRAME_LEN]);

typedef struct {
    uint8_t buf[KMLINK_FRAME_LEN];
    uint8_t len;
    uint32_t crc_errors;
} kmlink_rx_t;

// 逐 byte 餵入；組成一個有效幀時回傳 true 並填入 *s
bool kmlink_feed(kmlink_rx_t *rx, uint8_t byte, kmlink_state_t *s);
