// 鍵鼠沒認到時：判斷原因（經 kmlink 的 diag 告訴 S3-B 和 APP），並決定什麼時候讓 USB 口重新上電再認一次。
// ESP-IDF 的 USB 主機識別失敗後會把口停用，等人拔插；很多用戶的「插上了卻偵測不到」就是停在這裡（2026-12-15）。
// 純函式，tests/test_host.c 在電腦上測。
#pragma once
#include <stdbool.h>
#include <stddef.h>
#include <stdint.h>
#include "s3_hub.h"

typedef struct {
    bool conn;          // USB 口上有東西（D+ 或 D- 被拉高）
    bool kbd, mouse;    // 已經能用的。鍵盤自帶的「鼠標介面」這類還沒送過資料的不算，見 iface_order.h
    bool idle;          // 這兩秒沒有按鍵也沒有移動
    bool over;          // 板上限流開關或外接 Hub 下游埠回報過流
    uint8_t devices;    // 驅動知道的設備，包括識別失敗的
    uint8_t ready;      // 其中識別完成的
    uint8_t hubs;
    uint8_t fails;      // 仍然有連接但重置或枚舉失敗的下游口數，拔掉該口就扣回
    uint8_t pending;    // Hub 仍在上電、查狀態或枚舉的口，可能還看不到 EP0
    uint8_t channels;   // HCD 目前使用的 USB 通道
} usb_seen_t;

typedef struct {
    uint32_t since, gone;
    uint8_t tries, devices, ready, have, pending, fails;
    uint8_t best;       // 試到現在認到過的。重新連接時東西會先消失再回來，不能當成新插的、把次數清零
    bool cut;           // 剛要求重新連接
} usb_watch_t;

#define USB_CHANNELS S3_USB_CHANNELS

// 回傳 true = 現在讓 USB 口重新上電。*diag 填入 KMLINK_D_*
bool usb_watch(usb_watch_t *w, const usb_seen_t *s, uint32_t now, uint8_t *diag);

// 設備的配置描述符裡有沒有鍵鼠（HID）或 Hub 介面。都沒有的（擴展塢的讀卡器、網卡等）不用接，把 USB 通道留給鍵鼠
bool usb_config_useful(const uint8_t *d, size_t len);

// 每個 HID 介面只保留驅動實際讀的第一個 IN 端點，驅動佔用介面時每個端點都要一個 USB 通道，
// 8 個通道用完時整個介面就打不開。輪詢間隔寫成 0 的也改成 10 ms，不然驅動不接
void usb_config_trim(uint8_t *d, size_t len);
