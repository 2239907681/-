// USB 複合裝置。Android 模式：介面 0 觸控屏、介面 1 給 APP 用的數據通道。
// iOS 模式：只有介面 0「相對滑鼠 + 觸控板」（手機要打開輔助使用的縮放），見 usb.c。
#pragma once
#include <stdbool.h>
#include <stdint.h>
#include "mapper.h"

uint16_t usb_vid(void);
uint16_t usb_pid(void);
const char *usb_product(void);
const char *usb_maker(void);
const char *usb_interface_name(void);
uint16_t usb_device_revision(void);
void usb_init(bool ios, unsigned options);        // 開機時決定一次，改了要重新開機。fresh：序號每次插電換一個（見 usbid.h）
const char *usb_fresh_serial(void);     // 這次用的序號；固定模式是 NULL
bool usb_ios(void);
void usb_disconnect(void);                  // 重新開機前先讓手機知道板子拔掉了
void usb_pad_dump(void);
void usb_set_dummy(float x, float y);       // iOS 墊底手指位置（手機直放座標 0..1）                    // iOS 診斷：印出手指按放紀錄（#PAD 行）
// 送出目前觸點（座標已轉成手機直屏方向）。沒有變化時不送；USB 忙時回傳 false，下次再試。
bool usb_send_touch(const touch_t panel[MAPPER_SLOTS], uint32_t now_ms, uint8_t min_ms);
// 只有 iOS 模式有鼠標：遊戲游標用系統指標（AssistiveTouch），和觸控板同一個介面
bool usb_send_mouse(uint8_t buttons, int32_t dx, int32_t dy);
uint32_t usb_touch_reports(void);
bool usb_mounted(void);                     // 手機已經把板子當成 USB 裝置接上
void usb_touch_stats(uint32_t *busy, uint32_t *max_gap, uint32_t *downs);
