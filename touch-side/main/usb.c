// 更換 VID/PID 時，APP 端要同步改這兩處，並與韌體一起更新，否則 APP 找不到 S3-B：
//   android-app/res/xml/usb_devices.xml                  vendor-id / product-id（十進位）
//   android-app/src/com/diy/keymapper/UsbLink.java       VID / PID 常量
#include "usb.h"
#include "applink.h"
#include "usbid.h"
#include "usb_pairs.h"
#include "bootloader_random.h"
#include "esp_attr.h"
#include "esp_random.h"
#include "esp_system.h"
#include "mbedtls/sha256.h"
#include <math.h>
#include <stdio.h>
#include "esp_timer.h"
#include <string.h>
#include "esp_mac.h"
#include "tinyusb.h"
#include "class/hid/hid_device.h"

#define USB_VID 0x303A          // Espressif
#define USB_PID 0x4010          // 開發用，等專屬 PID 下來再換
#define USB_PID_IOS 0x4015      // iOS 模式用另一個 PID，免得主機沿用 Android 模式的描述符；描述符改了就換一個（0x4011 = 沒有 Scan Time）

#define RID_TOUCH    1
#define RID_MAXCOUNT 2
#define KEEPALIVE_MS 20

// Android 模式只報觸控螢幕和 APP 通道。以前還報了鼠標、鍵盤，但早就不送資料，
// 有些遊戲偵測到鍵鼠會切換操作方式，所以 2026-12-15 拿掉
enum { ITF_TOUCH, ITF_APP, ITF_COUNT };

#define FINGER \
    0x05, 0x0D, 0x09, 0x22, 0xA1, 0x02,            /* Digitizer / Finger / Logical */ \
    0x09, 0x42, 0x15, 0x00, 0x25, 0x01, 0x75, 0x01, 0x95, 0x01, 0x81, 0x02,   /* Tip Switch */ \
    0x95, 0x07, 0x81, 0x03,                                                   /* 填充 */ \
    0x09, 0x51, 0x25, MAPPER_SLOTS - 1, 0x75, 0x08, 0x95, 0x01, 0x81, 0x02,   /* Contact ID */ \
    0x05, 0x01, 0x26, 0xFF, 0x7F, 0x75, 0x10, 0x09, 0x30, 0x81, 0x02, 0x09, 0x31, 0x81, 0x02,   /* X Y */ \
    0xC0

// 與 touch-test 相同，已在手機上實測
static const uint8_t touch_desc[] = {
    0x05, 0x0D, 0x09, 0x04, 0xA1, 0x01, 0x85, RID_TOUCH,
    FINGER, FINGER, FINGER, FINGER, FINGER, FINGER, FINGER, FINGER,
    0x05, 0x0D, 0x09, 0x54, 0x15, 0x00, 0x25, MAPPER_SLOTS, 0x75, 0x08, 0x95, 0x01, 0x81, 0x02,
    0x85, RID_MAXCOUNT, 0x09, 0x55, 0x25, MAPPER_SLOTS, 0x75, 0x08, 0x95, 0x01, 0xB1, 0x02,
    0xC0,
};
_Static_assert(MAPPER_SLOTS == 8, "touch_desc 寫死 8 根手指");

typedef struct __attribute__((packed)) {
    struct __attribute__((packed)) { uint8_t tip, id; uint16_t x, y; } c[MAPPER_SLOTS];
    uint8_t count;
} touch_report_t;

// ---------------------------------------------------------------- iOS 模式
// iPhone／iPad 不認觸控螢幕。改用「相對滑鼠 + 觸控板」：手機打開「輔助使用 → 縮放」（保持 1 倍）後，
// 觸控板的每根手指會變成獨立的觸控點，座標是絕對的、固定在手機直放的方向（和 Android 的觸控螢幕一樣）。
// 2026-12-09 用 ios-test 在 iPhone 15 Pro Max（iOS 27.2.1）實測：同時 5 指、兩指同動加第三指點按都不中斷。
// 描述符和 ios-test 的「滑鼠+觸控板」（F2）逐 byte 相同；滑鼠集合留著但不送資料（拿掉它沒有測過）。
#define IOS_FINGERS 7
#define RID_IOS_MOUSE 1
#define RID_IOS_PAD   2
#define IOS_MOUSE \
    0x05, 0x01, 0x09, 0x02, 0xA1, 0x01, 0x85, RID_IOS_MOUSE, \
    0x05, 0x01, 0x09, 0x01, 0xA1, 0x00, \
    0x05, 0x09, 0x19, 0x01, 0x29, 0x05, 0x15, 0x00, 0x25, 0x01, \
    0x75, 0x01, 0x95, 0x05, 0x81, 0x02, 0x95, 0x03, 0x81, 0x01, \
    0x05, 0x01, 0x09, 0x30, 0x09, 0x31, 0x16, 0x01, 0x80, 0x26, 0xFF, 0x7F, \
    0x75, 0x10, 0x95, 0x02, 0x81, 0x06, \
    0x09, 0x38, 0x15, 0x81, 0x25, 0x7F, 0x75, 0x08, 0x95, 0x01, 0x81, 0x06, \
    0xC0, 0xC0
// 一指：Tip、In Range、2 bit 填充、4 bit Contact ID，X、Y 0..4096
#define IOS_FINGER \
    0x05, 0x0D, 0x09, 0x22, 0xA1, 0x02, \
    0x09, 0x42, 0x15, 0x00, 0x25, 0x01, 0x75, 0x01, 0x95, 0x01, 0x81, 0x02, \
    0x09, 0x32, 0x81, 0x02, \
    0x75, 0x02, 0x81, 0x03, \
    0x75, 0x04, 0x25, 0x0F, 0x09, 0x51, 0x81, 0x02, \
    0x05, 0x01, 0x26, 0x00, 0x10, 0x75, 0x10, 0x55, 0x00, 0x65, 0x00, \
    0x09, 0x30, 0x35, 0x00, 0x46, 0x00, 0x00, 0x81, 0x02, \
    0x26, 0x00, 0x10, 0x09, 0x31, 0x81, 0x02, \
    0xC0
static const uint8_t ios_desc[] = {
    IOS_MOUSE,
    0x05, 0x0D, 0x09, 0x05, 0xA1, 0x01, 0x85, RID_IOS_PAD,
    IOS_FINGER, IOS_FINGER, IOS_FINGER, IOS_FINGER, IOS_FINGER, IOS_FINGER, IOS_FINGER,
    // Scan Time：這份報告的取樣時間，單位 100 µs，16 bit 循環（和 Windows 精確式觸控板一樣），讓手機用板子的時間算手指速度
    0x05, 0x0D, 0x55, 0x0C, 0x66, 0x01, 0x10, 0x15, 0x00, 0x47, 0xFF, 0xFF, 0x00, 0x00, 0x27, 0xFF, 0xFF, 0x00, 0x00,
    0x75, 0x10, 0x95, 0x01, 0x09, 0x56, 0x81, 0x02,
    0x55, 0x00, 0x65, 0x00, 0x45, 0x00,
    0x09, 0x54, 0x15, 0x00, 0x25, IOS_FINGERS, 0x75, 0x08, 0x95, 0x01, 0x81, 0x02,
    0xC0,
};

typedef struct __attribute__((packed)) {
    struct __attribute__((packed)) { uint8_t flags; uint16_t x, y; } f[IOS_FINGERS];   // flags：bit0 Tip、bit1 In Range、bit4-7 ID
    uint16_t scan_time;
    uint8_t count;
} pad_report_t;
_Static_assert(sizeof(pad_report_t) == 38, "觸控板報告長度要和描述符一致");

static bool ios;

typedef struct __attribute__((packed)) { uint8_t buttons; int16_t x, y; int8_t wheel; } mouse_report_out_t;

_Static_assert(sizeof(touch_report_t) + 1 <= CFG_TUD_HID_EP_BUFSIZE, "HID buffer too small");

static tusb_desc_device_t device_desc = {
    .bLength = sizeof(tusb_desc_device_t), .bDescriptorType = TUSB_DESC_DEVICE, .bcdUSB = 0x0200,
    .bMaxPacketSize0 = CFG_TUD_ENDPOINT0_SIZE,
    .idVendor = USB_VID, .idProduct = USB_PID, .bcdDevice = 0x0120,
    .iManufacturer = 1, .iProduct = 2, .iSerialNumber = 3, .bNumConfigurations = 1,
};
static char serial[USBID_LEN + 1];  // 晶片 MAC（12 位大寫十六進位），或每次插電更換的序號；usb_init 開頭填入
static char product[USBID_NAME_LEN + 1];
static const char *strings[] = {(const char[]){0x09, 0x04}, "CHY Lab", "Input Bridge", serial, "Config"};

#define CFG_LEN (TUD_CONFIG_DESC_LEN + TUD_HID_DESC_LEN + TUD_VENDOR_DESC_LEN)
static const uint8_t config_desc[] = {
    TUD_CONFIG_DESCRIPTOR(1, ITF_COUNT, 0, CFG_LEN, 0, 250),
    TUD_HID_DESCRIPTOR(ITF_TOUCH, 0, HID_ITF_PROTOCOL_NONE, sizeof(touch_desc), 0x81, 64, 1),
    TUD_VENDOR_DESCRIPTOR(ITF_APP, 4, 0x03, 0x83, 64),
};

// iOS 模式只有一個 HID 介面（滑鼠+觸控板），沒有給 APP 的資料通道（iPhone 上沒有 APP）
static const uint8_t ios_config_desc[] = {
    // 耗電宣告和 ios-test 一樣 100 mA：iPhone 對外供電有限，宣告太大可能被拒（「此配件需要太多電量」）
    TUD_CONFIG_DESCRIPTOR(1, 1, 0, TUD_CONFIG_DESC_LEN + TUD_HID_DESC_LEN, 0, 100),
    TUD_HID_DESCRIPTOR(0, 0, HID_ITF_PROTOCOL_NONE, sizeof(ios_desc), 0x81, 64, 1),
};

uint8_t const *tud_hid_descriptor_report_cb(uint8_t itf)
{
    return ios ? ios_desc : touch_desc;
}

uint16_t tud_hid_get_report_cb(uint8_t itf, uint8_t id, hid_report_type_t type, uint8_t *buf, uint16_t len)
{
    if (!ios && itf == ITF_TOUCH && type == HID_REPORT_TYPE_FEATURE && id == RID_MAXCOUNT && len >= 1) {
        buf[0] = MAPPER_SLOTS;
        return 1;
    }
    return 0;
}
void tud_hid_set_report_cb(uint8_t itf, uint8_t id, hid_report_type_t type, uint8_t const *buf, uint16_t len) {}

static uint8_t board_info[USBID_INFO];
#define USBID_BOARD 2

// 換輸出模式的廠商請求（見 applink.h）。回覆完狀態階段才交給主迴圈，主機先收到成功再看到板子重新開機
bool tud_vendor_control_xfer_cb(uint8_t rhport, uint8_t stage, tusb_control_request_t const *req)
{
    if (usbid_query(req->bmRequestType, req->bRequest, req->wValue, req->wIndex, req->wLength))   // 唯讀，不會改任何設定
        return stage == CONTROL_STAGE_SETUP ? tud_control_xfer(rhport, req, board_info, sizeof board_info) : true;
    if (req->bmRequestType_bit.direction == TUSB_DIR_IN) return false;
    bool mode = req->bRequest == USB_REQ_SET_MODE && req->wValue <= 1, dl = req->bRequest == USB_REQ_DOWNLOAD && !req->wValue;
    if ((!mode && !dl) || req->wLength) return false;
    if (stage == CONTROL_STAGE_SETUP) return tud_control_status(rhport, req);
    if (stage == CONTROL_STAGE_ACK) { if (dl) app_request_download(); else app_request_mode(req->wValue == 1); }
    return true;
}

static volatile uint32_t touch_reports;
void tud_hid_report_complete_cb(uint8_t itf, uint8_t const *report, uint16_t len)
{
    if (itf == ITF_TOUCH) touch_reports++;
}
uint32_t usb_touch_reports(void) { return touch_reports; }

// 診斷：手指按著時 USB 沒空送出的次數、兩次送出的最長間隔、新按下的手指數；讀取後歸零
static volatile uint32_t stat_busy, stat_gap, stat_downs;

void usb_touch_stats(uint32_t *busy, uint32_t *max_gap, uint32_t *downs)
{
    *busy = stat_busy; *max_gap = stat_gap; *downs = stat_downs;
    stat_busy = stat_gap = stat_downs = 0;
}

static RTC_NOINIT_ATTR usbid_rec_t id_rec;
static bool fresh;
const char *usb_fresh_serial(void) { return fresh ? serial : NULL; }

static RTC_NOINIT_ATTR usbid_rec_t name_rec, label_rec, pair_rec;
static usbid_labels_t labels;
const char *usb_maker(void) { return strings[1]; }
const char *usb_interface_name(void) { return ios ? "" : strings[4]; }
uint16_t usb_device_revision(void) { return device_desc.bcdDevice; }
uint16_t usb_vid(void) { return device_desc.idVendor; }
uint16_t usb_pid(void) { return device_desc.idProduct; }
const char *usb_product(void) { return strings[2]; }

static void rotate_id(usbid_rec_t *rec, bool enabled)
{
    if (!enabled) { rec->magic = 0; return; }
    if (esp_reset_reason() != ESP_RST_POWERON && usbid_ok(rec)) return;
    uint8_t rnd[8];
    bootloader_random_enable();
    esp_fill_random(rnd, sizeof rnd);
    bootloader_random_disable();
    usbid_seal(rec, rnd);
}

void usb_init(bool ios_mode, unsigned options)
{
    ios = ios_mode;
    // 同次上電、切換模式時共用同一個產品配對。固定模式沿用舊版。
    bool change_pair = USB_PAIR_COUNT > 1 && (options & ID_BIT(ID_PAIR));
    rotate_id(&pair_rec, change_pair);
    const usb_pair_t *pair = &usb_pairs[usbid_pair_index(&pair_rec, USB_PAIR_COUNT, change_pair)];
    device_desc.idVendor = pair->vid;
    device_desc.idProduct = ios ? pair->ios : pair->android;
    // 必須在 TinyUSB 啟動前填好，手機列舉時才讀得到
    uint8_t mac[6];
    ESP_ERROR_CHECK(esp_efuse_mac_get_default(mac));
    snprintf(serial, sizeof serial, "%02X%02X%02X%02X%02X%02X", mac[0], mac[1], mac[2], mac[3], mac[4], mac[5]);

    fresh = (options & ID_BIT(ID_SERIAL)) != 0;
    bool rename = (options & ID_BIT(ID_PRODUCT)) != 0;
    // 軟重啟沿用既有亂數。名稱與版本使用不同位元組。
    rotate_id(&id_rec, fresh);
    rotate_id(&name_rec, rename);
    rotate_id(&label_rec, options & (ID_BIT(ID_MAKER) | ID_BIT(ID_INTERFACE) | ID_BIT(ID_REVISION)));
    usbid_labels(&labels, options, &label_rec);
    strings[1] = labels.maker;
    strings[4] = labels.interface;
    device_desc.bcdDevice = labels.revision;
    if (fresh) usbid_serial(serial, &id_rec);
    if (rename) {
        usbid_product(product, &name_rec);
        strings[2] = product;
    } else strings[2] = "Input Bridge";
    uint8_t seed[USBID_SEED], sha[32];
    usbid_seed(seed, mac);
    ESP_ERROR_CHECK(mbedtls_sha256(seed, sizeof seed, sha, 0) ? ESP_FAIL : ESP_OK);
    usbid_info(board_info, USBID_BOARD, ios, fresh, APP_PROTOCOL_VERSION, sha);

    const tinyusb_config_t cfg = {
        .device_descriptor = &device_desc,
        .string_descriptor = strings,
        .string_descriptor_count = sizeof(strings) / sizeof(strings[0]),
        .configuration_descriptor = ios ? ios_config_desc : config_desc,
    };
    ESP_ERROR_CHECK(tinyusb_driver_install(&cfg));
}

bool usb_mounted(void) { return tud_mounted(); }
bool usb_ios(void) { return ios; }

void usb_disconnect(void)
{
    tud_disconnect();
}

static uint16_t coord(float v) { return (uint16_t)lroundf((v < 0 ? 0 : v > 1 ? 1 : v) * 32767); }

// iOS：手指固定佔自己那一格（第 i 槽永遠放第 i 格，7 格全送）。
// 實測緊排（只送按著的手指）也能用，但抬起時座標是 0，觸點會先跳到左上角再放開，遊戲裡會甩一下視角；
// 固定格在抬起時沿用最後的位置。第 7 格留給墊底手指，映射在 iOS 模式最多用 6 指。
// 墊底手指佔最後一格（映射在 iOS 模式最多用前 6 格），位置由主程式依鍵位的橫放方向換算好（手機直放座標 0..1）
#define PAD_DUMMY (IOS_FINGERS - 1)
static uint16_t dummy_x = 2048, dummy_y = 20;

void usb_set_dummy(float x, float y)
{
    dummy_x = (uint16_t)lroundf((x < 0 ? 0 : x > 1 ? 1 : x) * 4095);
    dummy_y = (uint16_t)lroundf((y < 0 ? 0 : y > 1 ? 1 : y) * 4095);
}

// 診斷：每次手指按下／放開有變化的送出，記下時間和 7 指的按下狀態，主程式每 0.5 秒印成 #PAD 行
#define PAD_LOG_N 128
static struct { uint32_t ms; uint8_t mask, forced; } pad_log[PAD_LOG_N];
static volatile uint32_t pad_log_w;
static uint32_t pad_log_r, pad_merged;

void usb_pad_dump(void)
{
    uint32_t w = pad_log_w;
    if (w - pad_log_r > PAD_LOG_N) { printf("#PAD 漏記 %lu 筆\n", (unsigned long)(w - pad_log_r - PAD_LOG_N)); pad_log_r = w - PAD_LOG_N; }
    for (; pad_log_r != w; pad_log_r++) {
        const typeof(pad_log[0]) *e = &pad_log[pad_log_r % PAD_LOG_N];
        char b[IOS_FINGERS + 1];
        for (int i = 0; i < IOS_FINGERS; i++) b[i] = e->mask >> i & 1 ? '1' + i : '.';
        b[IOS_FINGERS] = 0;
        printf("#PAD %lu %s%s\n", (unsigned long)e->ms, b, e->forced ? " 補送放開" : "");
    }
    if (pad_merged) { printf("#PAD 兩次送出之間同一指按放了兩次以上：%lu\n", (unsigned long)pad_merged); pad_merged = 0; }
}

static bool send_pad(const touch_t t[MAPPER_SLOTS], uint32_t now, uint8_t min_ms)
{
    static bool reported[IOS_FINGERS], seen[IOS_FINGERS];
    static uint8_t flips[IOS_FINGERS];          // 上次送出後這一指按下／放開變了幾次
    static uint16_t lx[IOS_FINGERS], ly[IOS_FINGERS];
    static pad_report_t prev;
    static uint32_t prev_ms;
    if (!tud_mounted()) {
        memset(reported, 0, sizeof reported);
        memset(seen, 0, sizeof seen);
        memset(flips, 0, sizeof flips);
        memset(&prev, 0, sizeof prev);
        return true;
    }
    pad_report_t r = {.count = IOS_FINGERS};
    bool down[IOS_FINGERS], any_down = false, tips = false, was_down = false, forced = false;
    int real = 0;
    for (int i = 0; i < PAD_DUMMY; i++) {
        if (t[i].down != seen[i]) { seen[i] = t[i].down; if (flips[i] < 255) flips[i]++; }
        down[i] = t[i].down;
        // 放開還沒送到手機，同一指又按下了：這一份先送放開，下一份再送按下，否則手機看到的是同一根手指一路拖過去
        if (down[i] && reported[i] && flips[i] >= 2) { down[i] = false; forced = true; }
        if (down[i]) {
            lx[i] = (uint16_t)lroundf((t[i].x < 0 ? 0 : t[i].x > 1 ? 1 : t[i].x) * 4095);
            ly[i] = (uint16_t)lroundf((t[i].y < 0 ? 0 : t[i].y > 1 ? 1 : t[i].y) * 4095);
        }
        real += down[i];
    }
    // 縮放的三指手勢：畫面上只要剛好 3 指，縮放就把觸控全部取消、之後延遲 0.5 秒、等手指全放開再整段重播
    // （2026-12-09 F9／F10 實測；2 指、4 指以上、2 直接跳 4 都沒事）。真實手指剛好 3 根時，
    // 同一份報告裡多放一根墊底手指，總數永遠跳過 3。
    down[PAD_DUMMY] = real == 3;
    lx[PAD_DUMMY] = dummy_x;
    ly[PAD_DUMMY] = dummy_y;
    for (int i = 0; i < IOS_FINGERS; i++) {
        r.f[i].flags = (down[i] ? 3 : 0) | i << 4;
        r.f[i].x = lx[i];
        r.f[i].y = ly[i];
        tips |= down[i] != reported[i];
        was_down |= reported[i];
        any_down |= down[i];
    }
    if (!any_down && !was_down) { prev = r; memset(flips, 0, sizeof flips); return true; }   // 全部放開，抬起也送過了
    if (any_down && !memcmp(&r, &prev, sizeof r) && now - prev_ms < KEEPALIVE_MS) return true;
    if (!tips && now - prev_ms < min_ms) return true;
    r.scan_time = (uint16_t)(esp_timer_get_time() / 100);
    if (!tud_hid_n_ready(0) || !tud_hid_n_report(0, RID_IOS_PAD, &r, sizeof r)) {
        if (any_down) stat_busy++;
        return false;
    }
    if (was_down && now - prev_ms > stat_gap) stat_gap = now - prev_ms;
    uint8_t mask = 0;
    for (int i = 0; i < IOS_FINGERS; i++) {
        if (down[i] && !reported[i]) stat_downs++;
        if (flips[i] >= 2 && down[i] == reported[i]) pad_merged++;     // 漏掉一次完整的按放（極短的點擊）
        mask |= down[i] << i;
        reported[i] = down[i];
        flips[i] = down[i] != t[i].down;        // 補送放開的那一指，按下還沒送
    }
    if (tips) {
        const uint32_t w = pad_log_w;
        pad_log[w % PAD_LOG_N].ms = now;
        pad_log[w % PAD_LOG_N].mask = mask;
        pad_log[w % PAD_LOG_N].forced = forced;
        pad_log_w = w + 1;
    }
    prev = r;
    prev.scan_time = 0;                         // 比對「有沒有變化」時不算時間
    prev_ms = now;
    return true;
}

bool usb_send_touch(const touch_t t[MAPPER_SLOTS], uint32_t now, uint8_t min_ms)
{
    if (ios) return send_pad(t, now, min_ms);
    static bool reported[MAPPER_SLOTS];
    static touch_report_t prev;
    static uint32_t prev_ms;
    if (!tud_mounted()) {                       // 重新插線後手機端沒有任何觸點
        memset(reported, 0, sizeof reported);
        memset(&prev, 0, sizeof prev);
        return true;
    }
    touch_report_t r = {0};
    bool any_down = false, tips = false, was_down = false;
    for (int i = 0; i < MAPPER_SLOTS; i++) {
        tips |= t[i].down != reported[i];
        was_down |= reported[i];
        if (!t[i].down && !reported[i]) continue;
        r.c[r.count].tip = t[i].down;           // 剛抬起的手指明確送一次 tip=0
        r.c[r.count].id = i;
        r.c[r.count].x = coord(t[i].x);
        r.c[r.count].y = coord(t[i].y);
        r.count++;
        any_down |= t[i].down;
    }
    if (r.count == 0) { prev = r; return true; }
    if (any_down && !memcmp(&r, &prev, sizeof r) && now - prev_ms < KEEPALIVE_MS) return true;
    if (!tips && now - prev_ms < min_ms) return true;            // 限制回報率：只移動時等到間隔到了再送最新位置
    if (!tud_hid_n_ready(ITF_TOUCH) || !tud_hid_n_report(ITF_TOUCH, RID_TOUCH, &r, sizeof r)) {
        if (any_down) stat_busy++;
        return false;
    }
    if (was_down && now - prev_ms > stat_gap) stat_gap = now - prev_ms;
    for (int i = 0; i < MAPPER_SLOTS; i++) {
        if (t[i].down && !reported[i]) stat_downs++;
        reported[i] = t[i].down;
    }
    prev = r;
    prev_ms = now;
    return true;
}

static int32_t clamp(int32_t v, int32_t m) { return v < -m ? -m : v > m ? m : v; }

bool usb_send_mouse(uint8_t buttons, int32_t dx, int32_t dy)
{
    static uint8_t prev;
    static int32_t ax, ay;                      // 送不出去的位移留到下次
    if (!ios) return true;
    ax += dx; ay += dy;
    if (buttons == prev && !ax && !ay) return true;
    const mouse_report_out_t r = {buttons, clamp(ax, 32767), clamp(ay, 32767), 0};
    if (!tud_hid_n_ready(0) || !tud_hid_n_report(0, RID_IOS_MOUSE, &r, sizeof r)) return false;
    ax -= r.x; ay -= r.y;
    prev = buttons;
    return true;
}
