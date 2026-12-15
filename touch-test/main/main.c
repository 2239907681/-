// 觸控測試固件：ESP32-S3 用原生 USB 口模擬 8 點觸控屏。
// 每按一次 BOOT 鍵執行下一項測試，不按不會有任何動作。
//   測試 1  直屏：單指畫一個「厂」字（左上 -> 右上，再回左上 -> 左下）
//   測試 2  橫屏：同樣的「厂」字，座標按橫屏換算（驗證旋轉）
//   測試 3  五指同時畫圈（驗證多點觸控）
//   測試 4  橫屏 FPS 模擬：左手推搖桿 + 右手轉視角 + 第三指連點，並統計回報率
#include <math.h>
#include <string.h>
#include "freertos/FreeRTOS.h"
#include "freertos/task.h"
#include "driver/gpio.h"
#include "esp_log.h"
#include "esp_timer.h"
#include "tinyusb.h"
#include "class/hid/hid_device.h"

static const char *TAG = "touch";

#define BOOT_BTN      GPIO_NUM_0
#define MAX_CONTACTS  8
#define RID_TOUCH     1
#define RID_MAXCOUNT  2
#define COORD_MAX     32767

// 手機橫屏方向：1 = 手機頂部朝左（最常見），0 = 手機頂部朝右
#define LANDSCAPE_TOP_LEFT 1

// ---------------------------------------------------------------- USB 描述符

#define FINGER \
    0x05, 0x0D,                   /* Usage Page (Digitizer)        */ \
    0x09, 0x22,                   /* Usage (Finger)                */ \
    0xA1, 0x02,                   /* Collection (Logical)          */ \
    0x09, 0x42,                   /*   Tip Switch                  */ \
    0x15, 0x00, 0x25, 0x01,       /*   0..1                        */ \
    0x75, 0x01, 0x95, 0x01, 0x81, 0x02, \
    0x95, 0x07, 0x81, 0x03,       /*   7 bit 填充                  */ \
    0x09, 0x51,                   /*   Contact Identifier          */ \
    0x25, MAX_CONTACTS - 1,       \
    0x75, 0x08, 0x95, 0x01, 0x81, 0x02, \
    0x05, 0x01,                   /*   Usage Page (Generic Desktop)*/ \
    0x26, 0xFF, 0x7F,             /*   0..32767                    */ \
    0x75, 0x10,                   \
    0x09, 0x30, 0x81, 0x02,       /*   X                           */ \
    0x09, 0x31, 0x81, 0x02,       /*   Y                           */ \
    0xC0

static const uint8_t report_desc[] = {
    0x05, 0x0D,                   // Usage Page (Digitizer)
    0x09, 0x04,                   // Usage (Touch Screen)
    0xA1, 0x01,                   // Collection (Application)
    0x85, RID_TOUCH,
    FINGER, FINGER, FINGER, FINGER, FINGER, FINGER, FINGER, FINGER,
    0x05, 0x0D,
    0x09, 0x54,                   // Contact Count
    0x15, 0x00, 0x25, MAX_CONTACTS,
    0x75, 0x08, 0x95, 0x01, 0x81, 0x02,
    0x85, RID_MAXCOUNT,
    0x09, 0x55,                   // Contact Count Maximum
    0x25, MAX_CONTACTS,
    0x75, 0x08, 0x95, 0x01, 0xB1, 0x02,
    0xC0,
};

typedef struct __attribute__((packed)) {
    uint8_t tip;
    uint8_t id;
    uint16_t x, y;
} contact_t;

typedef struct __attribute__((packed)) {
    contact_t c[MAX_CONTACTS];
    uint8_t count;
} touch_report_t;

// 1 byte report ID + 報告內容必須放進一個 64 byte 的 Full-Speed 封包
_Static_assert(sizeof(touch_report_t) + 1 <= 64, "report too large");
_Static_assert(sizeof(touch_report_t) + 1 <= CFG_TUD_HID_EP_BUFSIZE, "HID buffer too small");

static const tusb_desc_device_t device_desc = {
    .bLength = sizeof(tusb_desc_device_t),
    .bDescriptorType = TUSB_DESC_DEVICE,
    .bcdUSB = 0x0200,
    .bMaxPacketSize0 = CFG_TUD_ENDPOINT0_SIZE,
    .idVendor = 0x303A,           // Espressif
    .idProduct = 0x4004,
    .bcdDevice = 0x0100,
    .iManufacturer = 1,
    .iProduct = 2,
    .iSerialNumber = 3,
    .bNumConfigurations = 1,
};

static const char *string_desc[] = {
    (const char[]){0x09, 0x04}, "DIY", "ESP32-S3 Touch", "0001",
};

#define CFG_LEN (TUD_CONFIG_DESC_LEN + TUD_HID_DESC_LEN)
static const uint8_t config_desc[] = {
    TUD_CONFIG_DESCRIPTOR(1, 1, 0, CFG_LEN, 0, 250),
    // 最後的 1 = 1ms 輪詢，即 1000Hz
    TUD_HID_DESCRIPTOR(0, 0, HID_ITF_PROTOCOL_NONE, sizeof(report_desc), 0x81, 64, 1),
};

uint8_t const *tud_hid_descriptor_report_cb(uint8_t itf) { return report_desc; }

uint16_t tud_hid_get_report_cb(uint8_t itf, uint8_t id, hid_report_type_t type,
                               uint8_t *buf, uint16_t len)
{
    if (type == HID_REPORT_TYPE_FEATURE && id == RID_MAXCOUNT && len >= 1) {
        buf[0] = MAX_CONTACTS;
        return 1;
    }
    return 0;
}

void tud_hid_set_report_cb(uint8_t itf, uint8_t id, hid_report_type_t type,
                           uint8_t const *buf, uint16_t len) {}

static volatile uint32_t reports_done;   // 手機實際取走的報告數
void tud_hid_report_complete_cb(uint8_t itf, uint8_t const *report, uint16_t len)
{
    reports_done++;
}

// ---------------------------------------------------------------- 觸點管理

typedef struct {
    bool down;
    bool reported;                // 手機目前認為這根手指是按下的
    uint16_t x, y;
} finger_t;

static finger_t fingers[MAX_CONTACTS];

static uint16_t to_coord(float v)
{
    if (v < 0) v = 0;
    if (v > 1) v = 1;
    return (uint16_t)lroundf(v * COORD_MAX);
}

// 直屏座標：0..1，左上角為原點
static void finger_portrait(int id, float x, float y)
{
    fingers[id] = (finger_t){true, fingers[id].reported, to_coord(x), to_coord(y)};
}

// 橫屏座標：Android 把觸控屏座標視為直屏方向，所以要先轉回直屏
static void finger_landscape(int id, float x, float y)
{
#if LANDSCAPE_TOP_LEFT
    finger_portrait(id, 1.0f - y, x);
#else
    finger_portrait(id, y, 1.0f - x);
#endif
}

static void finger_up(int id) { fingers[id].down = false; }

// 送出目前狀態。剛抬起的手指會明確送一次 tip=0，避免手機端按鍵卡住。
static bool flush(void)
{
    touch_report_t r = {0};
    for (int i = 0; i < MAX_CONTACTS; i++) {
        if (!fingers[i].down && !fingers[i].reported) continue;
        r.c[r.count++] = (contact_t){fingers[i].down, i, fingers[i].x, fingers[i].y};
    }
    if (r.count == 0) return true;

    int64_t deadline = esp_timer_get_time() + 100000;
    while (!tud_hid_ready()) {
        if (!tud_mounted() || esp_timer_get_time() > deadline) return false;
        taskYIELD();
    }
    if (!tud_hid_report(RID_TOUCH, &r, sizeof r)) return false;
    for (int i = 0; i < MAX_CONTACTS; i++) fingers[i].reported = fingers[i].down;
    return true;
}

static void release_all(void)
{
    for (int i = 0; i < MAX_CONTACTS; i++) finger_up(i);
    if (!flush()) ESP_LOGW(TAG, "抬起報告未送出");
}

// ---------------------------------------------------------------- 測試

typedef void (*place_fn)(int id, float x, float y);

static void stroke(place_fn place, float x0, float y0, float x1, float y1)
{
    const int steps = 400;
    for (int i = 0; i <= steps; i++) {
        float t = (float)i / steps;
        place(0, x0 + (x1 - x0) * t, y0 + (y1 - y0) * t);
        flush();
        vTaskDelay(pdMS_TO_TICKS(2));
    }
    release_all();
    vTaskDelay(pdMS_TO_TICKS(200));
}

static void draw_corner(place_fn place)
{
    stroke(place, 0.25f, 0.30f, 0.75f, 0.30f);
    stroke(place, 0.25f, 0.30f, 0.25f, 0.70f);
}

static void test_five_fingers(void)
{
    for (int ms = 0; ms < 3000; ms += 2) {
        float a = ms / 1000.0f * 2 * (float)M_PI;
        for (int i = 0; i < 5; i++) {
            float cx = (i % 2) ? 0.68f : 0.32f;
            float cy = 0.25f + 0.12f * i;
            finger_portrait(i, cx + 0.08f * cosf(a), cy + 0.04f * sinf(a));
        }
        flush();
        vTaskDelay(pdMS_TO_TICKS(2));
    }
    release_all();
}

static void test_fps(void)
{
    uint32_t start_reports = reports_done;
    int64_t t0 = esp_timer_get_time(), now;
    while ((now = esp_timer_get_time() - t0) < 4000000) {
        float t = now / 1e6f;
        float push = t < 0.2f ? t / 0.2f : 1.0f;
        finger_landscape(0, 0.18f, 0.72f - 0.14f * push);                       // 搖桿向前
        finger_landscape(1, 0.62f + 0.10f * sinf(t * 2 * (float)M_PI), 0.45f);  // 左右轉視角
        if ((now / 100000) % 2) finger_landscape(2, 0.88f, 0.62f);              // 開火連點
        else finger_up(2);
        if (!flush()) break;
        vTaskDelay(1);
    }
    float secs = (esp_timer_get_time() - t0) / 1e6f;
    uint32_t n = reports_done - start_reports;
    release_all();
    ESP_LOGI(TAG, "回報率：%.0f Hz（%lu 份 / %.2f 秒）", n / secs, (unsigned long)n, secs);
}

static void wait_button(void)
{
    while (gpio_get_level(BOOT_BTN) == 0) vTaskDelay(pdMS_TO_TICKS(10));
    vTaskDelay(pdMS_TO_TICKS(30));
    while (gpio_get_level(BOOT_BTN) != 0) vTaskDelay(pdMS_TO_TICKS(10));
    vTaskDelay(pdMS_TO_TICKS(500));      // 留時間讓手離開
}

void app_main(void)
{
    const gpio_config_t btn = {
        .pin_bit_mask = 1ULL << BOOT_BTN,
        .mode = GPIO_MODE_INPUT,
        .pull_up_en = GPIO_PULLUP_ENABLE,
    };
    ESP_ERROR_CHECK(gpio_config(&btn));

    const tinyusb_config_t cfg = {
        .device_descriptor = &device_desc,
        .string_descriptor = string_desc,
        .string_descriptor_count = sizeof(string_desc) / sizeof(string_desc[0]),
        .configuration_descriptor = config_desc,
    };
    ESP_ERROR_CHECK(tinyusb_driver_install(&cfg));
    ESP_LOGI(TAG, "就緒，按 BOOT 鍵開始測試");

    for (int test = 0;; test = (test + 1) % 4) {
        wait_button();
        if (!tud_mounted()) {
            ESP_LOGW(TAG, "手機尚未識別 USB 裝置");
            test = (test + 3) % 4;       // 停在同一項
            continue;
        }
        ESP_LOGI(TAG, "測試 %d", test + 1);
        switch (test) {
        case 0: draw_corner(finger_portrait); break;
        case 1: draw_corner(finger_landscape); break;
        case 2: test_five_fingers(); break;
        case 3: test_fps(); break;
        }
        ESP_LOGI(TAG, "測試 %d 結束", test + 1);
    }
}
