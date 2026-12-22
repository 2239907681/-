// S3-A 專用，實作在 input-side/s3-hub.patch。只有 USB 主機任務接觸各個 port 物件。
#pragma once
#include <stdbool.h>
#include <stdint.h>

#define S3_USB_CHANNELS 8
enum { S3_RESERVE_NONE = 0, S3_RESERVE_EP0 = 1, S3_RESERVE_PAIR = 2 };
static inline bool s3_has_room(unsigned used, unsigned reserve) { return used < S3_USB_CHANNELS && reserve < S3_USB_CHANNELS - used; }

// 同一次 HCD 鎖內取樣。used 直接讀 HAL，不能用邏輯 pipe 數代替。
// fixed 是常駐通道，busy 是尚未收完的 EP0，parked 是沒綁通道的 EP0（含正在排隊的 waiting）。
typedef struct { unsigned used, fixed, busy, parked, waiting; } s3_channel_load_t;
s3_channel_load_t s3_channel_load(void);
unsigned s3_channels(void);
// reserve 是配置後至少須空出的通道數。僅限呼叫任務，不阻擋 USB 主機任務開 EP0。
void s3_reserve_channels(unsigned reserve);
// 只在 USB 主機任務的配置描述符回呼內呼叫。
bool s3_skip_port(const void *parent, uint8_t port);
// 只在 Hub 的控制傳輸完成回呼內使用。回傳 false 時交回 IDF 的整座 Hub 錯誤處理。
bool s3_port_control_error(void *port, uint8_t request, uint8_t feature);
void s3_port_hub_overcurrent(void *port, bool over);
unsigned s3_failed_ports(void);
unsigned s3_pending_ports(void);
bool s3_hub_overcurrent(void);
