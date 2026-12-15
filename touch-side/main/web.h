// S3-B 的 Wi-Fi 熱點和網頁版鍵位編輯（http://192.168.4.1/CHY.html）。按 BOOT 開關熱點，燈亮藍色表示開著
#pragma once
#include <stdbool.h>
#include <stdint.h>
#include "mapper.h"

void web_start(void);
void web_key_event(uint8_t code, bool down);    // 編輯中按下的鍵，給網頁綁定用；可從其他任務呼叫

// 由 main.c 實作
void app_touches(touch_t out[MAPPER_SLOTS]);
