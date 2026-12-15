// 鍵鼠沒認到時：判斷原因（經 kmlink 的 diag 告訴 S3-B 和 APP），並決定什麼時候讓 USB 口重新上電再認一次。
// ESP-IDF 的 USB 主機識別失敗後會把口停用，等人拔插；很多用戶的「插上了卻偵測不到」就是停在這裡（2026-12-15）。
// 純函式，tests/test_host.c 在電腦上測。
#pragma once
#include <stdbool.h>
#include <stdint.h>

typedef struct {
    bool conn;          // USB 口上有東西（D+ 或 D- 被拉高）
    bool kbd, mouse;    // 已經能用的
    bool idle;          // 這兩秒沒有按鍵也沒有移動
    bool over;          // 過流（只有一體板讀得到）
    uint8_t devices;    // 驅動知道的設備，包括識別失敗的
    uint8_t ready;      // 其中識別完成的
    uint8_t hubs;
    uint8_t channels;   // 用掉的 USB 通道，S3 只有 8 個：每個設備 1 個、Hub 再加 1 個、每個開著的介面 1 個
} usb_seen_t;

typedef struct { uint32_t since, gone; uint8_t tries, devices, have; } usb_watch_t;

#define USB_CHANNELS 8

// 回傳 true = 現在讓 USB 口重新上電。*diag 填入 KMLINK_D_*
bool usb_watch(usb_watch_t *w, const usb_seen_t *s, uint32_t now, uint8_t *diag);
