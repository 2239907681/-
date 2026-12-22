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
void usb_pad_dump(void);                    // iOS 診斷：印出手指按放紀錄（#PAD 行）
void usb_set_dummy(float x, float y);       // iOS 墊底手指位置（手機直放座標 0..1）
void usb_set_dummy_pair(float x0, float y0, float x1, float y1, bool look_relay);
bool usb_ios_dummies_ready(uint32_t now_ms, uint32_t min_age_ms); // 主墊底已在手機按下且滿指定毫秒
uint32_t usb_ios_dummy_wait(uint32_t now_ms, uint32_t min_age_ms); // 距離墊底落定滿 min_age_ms 還差幾毫秒（0 = 已就緒）
bool usb_ios_lift_settled(bool look_relay); // iOS 視角指抬起與墊底落定是否皆已送達手機
bool usb_ios_look_reported(bool look_relay); // iOS 目前是否已有視角指按下狀態送達手機
uint32_t usb_ios_pad_seq(void);             // iOS 觸控板報告成功送出序號
// 送出目前觸點（座標已轉成手機直屏方向）。沒有變化時不送；USB 忙時回傳 false，下次再試。
bool usb_send_touch(const touch_t panel[MAPPER_SLOTS], uint32_t now_ms, uint8_t min_ms);
// 只有 iOS 模式有鼠標：遊戲游標用系統指標（AssistiveTouch），和觸控板同一個介面
bool usb_send_mouse(uint8_t buttons, int32_t dx, int32_t dy);
bool usb_send_ios_cursor(bool active, uint32_t seq, uint8_t buttons, float x, float y, uint32_t now_ms);
uint32_t usb_touch_reports(void);
bool usb_mounted(void);                     // 手機已經把板子當成 USB 裝置接上，而且沒有休眠
int usb_phone_state(void);                  // 0 = 沒連上，1 = 連上，2 = 連過但沒動靜（手機鎖屏；或板子另外供電時手機被拔掉）
void usb_phone_watch(uint32_t now_ms, bool waiting);   // 映射迴圈每次呼叫；waiting = 這次有報告送不出去。需要時自動重接
uint16_t usb_phone_cuts(void);              // 自動重接了幾次
// Android 的輪盤抬起、全指抬起、三指以上報告累計次數，以及最後一次送出的觸點遮罩。
typedef struct { uint32_t joy_up, all_up, multi; uint8_t mask; } usb_android_diag_t;
usb_android_diag_t usb_android_diag(void);
bool usb_android_joy_wait(void);      // 只供映射任務在下一幀取用
void usb_touch_stats(uint32_t *busy, uint32_t *max_gap, uint32_t *downs);
