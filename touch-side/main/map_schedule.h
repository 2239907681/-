// 僅 S3-B。由 main.c 先引入 FreeRTOS 的 task.h。單元測試用同樣的 tick 介面。
#pragma once
#include <stdbool.h>
#include <stdint.h>

// HID 傳輸完成後要等 TinyUSB 任務清除端點的 busy。兩者同在核心 1，
// 映射若比 TinyUSB 優先且持續超過一個 tick，就會一直重試同一個忙碌端點。
// UART 接收仍是 12。即使沿用既有 sdkconfig（TinyUSB 預設 5），也保證 USB 先跑。
enum { MAP_PRIORITY = CONFIG_TINYUSB_TASK_PRIORITY > 11 ? 11 : CONFIG_TINYUSB_TASK_PRIORITY - 1 };
_Static_assert(MAP_PRIORITY > 0 && MAP_PRIORITY < CONFIG_TINYUSB_TASK_PRIORITY, "TinyUSB must preempt the mapper");

typedef struct {
    TickType_t wake;
    uint8_t late_run;
} map_clock_t;

// 輸入是累加位移和最新鍵態。逾時後從當前 tick 接續，避免照舊時鐘空跑補幀。
// 連續八次趕不上時讓出一個 tick 給 idle 等低優先任務，正常時維持每毫秒一輪。
static inline bool map_wait(map_clock_t *clock)
{
    if (xTaskDelayUntil(&clock->wake, 1) != pdFALSE) {
        clock->late_run = 0;
        return false;
    }
    if (++clock->late_run == 8) {
        vTaskDelay(1);
        clock->late_run = 0;
    }
    clock->wake = xTaskGetTickCount();
    return true;
}
