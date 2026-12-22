// 更換 VID/PID 時，APP 端要同步改這兩處，並與韌體一起更新，否則 APP 找不到 S3-B：
//   android-app/res/xml/usb_devices.xml                  vendor-id / product-id（十進位）
//   android-app/src/com/diy/keymapper/UsbLink.java       VID / PID 常量
#include "usb.h"
#include "applink.h"
#include "usbid.h"
#include "usb_pairs.h"
#include "phone_link.h"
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
#include "hal/usb_serial_jtag_ll.h"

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
#define RID_IOS_ABS   3
#define IOS_MOUSE \
    0x05, 0x01, 0x09, 0x02, 0xA1, 0x01, 0x85, RID_IOS_MOUSE, \
    0x05, 0x01, 0x09, 0x01, 0xA1, 0x00, \
    0x05, 0x09, 0x19, 0x01, 0x29, 0x05, 0x15, 0x00, 0x25, 0x01, \
    0x75, 0x01, 0x95, 0x05, 0x81, 0x02, 0x95, 0x03, 0x81, 0x01, \
    0x05, 0x01, 0x09, 0x30, 0x09, 0x31, 0x16, 0x01, 0x80, 0x26, 0xFF, 0x7F, \
    0x75, 0x10, 0x95, 0x02, 0x81, 0x06, \
    0x09, 0x38, 0x15, 0x81, 0x25, 0x7F, 0x75, 0x08, 0x95, 0x01, 0x81, 0x06, \
    0xC0, 0xC0
// 絕對座標滑鼠（Report ID 3）：3 鍵 + X、Y 0..32767；實測 iOS 直屏／橫屏皆自動對齊前景遊戲畫面，用於自訂游標呼出位置與 1:1 線性游標
#define IOS_ABS_MOUSE \
    0x05, 0x01, 0x09, 0x02, 0xA1, 0x01, 0x85, RID_IOS_ABS, \
    0x09, 0x01, 0xA1, 0x00, \
    0x35, 0x00, 0x45, 0x00, 0x55, 0x00, 0x65, 0x00, \
    0x05, 0x09, 0x19, 0x01, 0x29, 0x03, 0x15, 0x00, 0x25, 0x01, 0x75, 0x01, 0x95, 0x03, 0x81, 0x02, \
    0x75, 0x05, 0x95, 0x01, 0x81, 0x03, \
    0x05, 0x01, 0x09, 0x30, 0x09, 0x31, 0x15, 0x00, 0x26, 0xFF, 0x7F, 0x75, 0x10, 0x95, 0x02, 0x81, 0x02, \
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
    IOS_ABS_MOUSE,
};

typedef struct __attribute__((packed)) {
    struct __attribute__((packed)) { uint8_t flags; uint16_t x, y; } f[IOS_FINGERS];   // flags：bit0 Tip、bit1 In Range、bit4-7 ID
    uint16_t scan_time;
    uint8_t count;
} pad_report_t;
_Static_assert(sizeof(pad_report_t) == 38, "觸控板報告長度要和描述符一致");

static bool ios;

typedef struct __attribute__((packed)) { uint8_t buttons; int16_t x, y; int8_t wheel; } mouse_report_out_t;
typedef struct __attribute__((packed)) { uint8_t buttons; uint16_t x, y; } abs_mouse_report_t;
_Static_assert(sizeof(abs_mouse_report_t) == 5, "絕對滑鼠報告長度要和描述符一致");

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

static volatile usb_android_diag_t android_diag;
static bool joy_stalled;
bool usb_android_joy_wait(void) { return joy_stalled || !(android_diag.mask & 1); }
usb_android_diag_t usb_android_diag(void) { return android_diag; }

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

static bool pair_safe(const usb_pair_t *p)
{
    // 避開與 Android 內核滑鼠專用驅動撞號的兩組（04B4:0001 被 hid-cypress 搶走、06CB:0002 在 hid_ignore_list），
    // 不更動配對表以維持現有 APP 相容
    return !(p->vid == 0x04B4 && p->android == 0x0001) && !(p->vid == 0x06CB && p->android == 0x0002);
}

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
    while (change_pair && !pair_safe(&usb_pairs[usbid_pair_index(&pair_rec, USB_PAIR_COUNT, true)])) {
        pair_rec.magic = 0;
        rotate_id(&pair_rec, true);
    }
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
    // 剛通電時手機先看到的是晶片內建的序列埠（303A:1001）。直接換成觸控裝置，中間只隔幾微秒，有的手機跟不上、停在舊的那個，
    // 所以先把 D+、D- 拉低 200 ms，讓手機清楚看到拔掉了。切換後要還原，不然 APP 燒錄進下載模式時序列埠出不來
    static const usb_serial_jtag_pull_override_vals_t unplug = {.dp_pd = true, .dm_pd = true};
    usb_serial_jtag_ll_phy_enable_pull_override(&unplug);
    vTaskDelay(pdMS_TO_TICKS(200));
    ESP_ERROR_CHECK(tinyusb_driver_install(&cfg));
    usb_serial_jtag_ll_phy_disable_pull_override();
}


// ---------------------------------------------------------------- 手機連線：自動恢復和給網頁看的狀態（判斷規則在 phone_link.h）
static phone_link_t phone;
static volatile bool cut;                       // 自己斷開後，手機還沒重新認到；這段時間 tud_mounted() 仍是舊的 true
void tud_mount_cb(void) { cut = false; }
static bool linked(void) { return !cut && tud_mounted(); }

int usb_phone_state(void)
{
    return !linked() ? 0 : tud_suspended() ? 2 : 1;
}
bool usb_mounted(void) { return usb_phone_state() == 1; }
uint16_t usb_phone_cuts(void) { return phone.cuts; }

void usb_phone_watch(uint32_t now, bool waiting)
{
    switch (phone_link_step(&phone, now, linked(), tud_suspended(), waiting, touch_reports)) {
    case PHONE_CUT: cut = true; tud_disconnect(); break;
    case PHONE_JOIN: tud_connect(); break;
    default: break;
    }
}
bool usb_ios(void) { return ios; }

void usb_disconnect(void)
{
    tud_disconnect();
}

static uint16_t coord(float v) { return (uint16_t)lroundf((v < 0 ? 0 : v > 1 ? 1 : v) * 32767); }

// iOS：手指固定佔自己那一格（第 i 槽永遠放第 i 格，7 格全送）。
// 實測緊排（只送按著的手指）也能用，但抬起時座標是 0，觸點會先跳到左上角再放開，遊戲裡會甩一下視角；
// 固定格在抬起時沿用最後的位置。第 7 格留給墊底手指，映射在 iOS 模式最多用 6 指。
// 墊底手指：主墊底固定佔最後一格 PAD_DUMMY（映射在 iOS 模式最多用前 6 格）；
// 當非視角鍵 >=2 且視角指抬起（如先按 W+Q 或大鳥自動抬手期間）時，臨時借用一格空閒按鍵槽放副墊底湊滿 4 指（跳過 iOS 縮放的 3 指攔截），
// 並在整個多鍵按住期間鎖定墊底不重按，確保後續視角指落下、雙指接力或第 4 鍵放開時，絕不會有新墊底觸點搶走《和平精英》視角控制權。
#define PAD_DUMMY (IOS_FINGERS - 1)
static uint16_t dummy_x[2] = {1433, 1270}, dummy_y[2] = {41, 41};
static bool pad_look_relay = true;
static bool pad_reported[IOS_FINGERS], pad_padded[IOS_FINGERS];
static uint32_t pad_dummy_since_ms, pad_sent_seq;

static uint16_t pad_coord(float v)
{
    return (uint16_t)lroundf((v < 0 ? 0 : v > 1 ? 1 : v) * 4095);
}

void usb_set_dummy(float x, float y)
{
    float x1 = x >= 0.08f ? x - 0.04f : x + 0.04f;
    dummy_x[0] = pad_coord(x);
    dummy_y[0] = pad_coord(y);
    dummy_x[1] = pad_coord(x1);
    dummy_y[1] = pad_coord(y);
}

void usb_set_dummy_pair(float x0, float y0, float x1, float y1, bool look_relay)
{
    dummy_x[0] = pad_coord(x0);
    dummy_y[0] = pad_coord(y0);
    dummy_x[1] = pad_coord(x1);
    dummy_y[1] = pad_coord(y1);
    pad_look_relay = look_relay;
}

bool usb_ios_dummies_ready(uint32_t now_ms, uint32_t min_age_ms)
{
    return pad_padded[PAD_DUMMY] && (uint32_t)(now_ms - pad_dummy_since_ms) >= min_age_ms;
}

uint32_t usb_ios_dummy_wait(uint32_t now_ms, uint32_t min_age_ms)
{
    if (!pad_padded[PAD_DUMMY]) return min_age_ms;
    uint32_t age = (uint32_t)(now_ms - pad_dummy_since_ms);
    return age >= min_age_ms ? 0 : (min_age_ms - age);
}

bool usb_ios_lift_settled(bool look_relay)
{
    int first_btn = look_relay ? 3 : 2;
    for (int i = 1; i < first_btn; i++) {
        if (pad_reported[i]) return false;
    }
    return pad_padded[PAD_DUMMY];
}

bool usb_ios_look_reported(bool look_relay)
{
    int first_btn = look_relay ? 3 : 2;
    for (int i = 1; i < first_btn; i++) {
        if (pad_reported[i]) return true;
    }
    return false;
}

uint32_t usb_ios_pad_seq(void)
{
    return pad_sent_seq;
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
    static bool seen[IOS_FINGERS];
    static uint8_t flips[IOS_FINGERS];          // 上次送出後這一指按下／放開變了幾次
    static uint16_t lx[IOS_FINGERS], ly[IOS_FINGERS];
    static pad_report_t prev;
    static uint32_t prev_ms;
    if (!linked()) {
        memset(pad_reported, 0, sizeof pad_reported);
        memset(pad_padded, 0, sizeof pad_padded);
        memset(seen, 0, sizeof seen);
        memset(flips, 0, sizeof flips);
        memset(&prev, 0, sizeof prev);
        return true;
    }
    pad_report_t r = {.count = IOS_FINGERS};
    bool down[IOS_FINGERS], pad[IOS_FINGERS] = {false};
    bool any_down = false, tips = false, was_down = false, forced = false;
    int real = 0;
    for (int i = 0; i < PAD_DUMMY; i++) {
        if (t[i].down != seen[i]) { seen[i] = t[i].down; if (flips[i] < 255) flips[i]++; }
        down[i] = t[i].down;
        // 放開還沒送到手機，同一指又按下了；或這一格上一份報告正被副墊底佔用（pad_padded[i]）：
        // 這一份先送放開，下一份再送按下，否則手機看到的是同一根手指一路拖過去
        if (down[i] && pad_reported[i] && (flips[i] >= 2 || pad_padded[i])) { down[i] = false; forced = true; }
        if (down[i]) {
            lx[i] = pad_coord(t[i].x);
            ly[i] = pad_coord(t[i].y);
        }
        real += down[i];
    }

    int first_btn = pad_look_relay ? 3 : 2;
    int look_cnt = 0, key_cnt = down[0] ? 1 : 0;
    for (int i = 1; i < first_btn; i++) look_cnt += down[i];
    for (int i = first_btn; i < PAD_DUMMY; i++) key_cnt += down[i];

    // 縮放的三指手勢：畫面上只要剛好 3 指，縮放就把觸控全部取消；同時《和平精英》只要有空白處觸點在視角指之後落下就會搶走視角。
    // 因此當非視角鍵 >= 2 時，趁視角指未按下（或自動抬手期間 look_cnt == 0）提前落定雙墊底湊成 4 指，並在按住期間全程鎖住不放！
    down[PAD_DUMMY] = false;
    lx[PAD_DUMMY] = dummy_x[0];
    ly[PAD_DUMMY] = dummy_y[0];
    if (key_cnt >= 2) {
        if (look_cnt == 0 || pad_padded[PAD_DUMMY] || real == 3)
            down[PAD_DUMMY] = pad[PAD_DUMMY] = true;
    } else if (real == 3) {
        down[PAD_DUMMY] = pad[PAD_DUMMY] = true;
    }

    int d2_slot = -1;
    for (int i = first_btn; i < PAD_DUMMY; i++) {
        if (pad_padded[i]) { d2_slot = i; break; }
    }
    if (d2_slot >= 0) {
        if (pad[PAD_DUMMY] && key_cnt >= 2 && !t[d2_slot].down) {
            down[d2_slot] = pad[d2_slot] = true;
            lx[d2_slot] = dummy_x[1];
            ly[d2_slot] = dummy_y[1];
        }
    } else if (pad[PAD_DUMMY] && look_cnt == 0 && key_cnt >= 2 && (real + 1) == 3) {
        for (int i = PAD_DUMMY - 1; i >= first_btn; i--) {
            if (!t[i].down && !down[i] && !pad_reported[i]) {
                down[i] = pad[i] = true;
                lx[i] = dummy_x[1];
                ly[i] = dummy_y[1];
                d2_slot = i;
                break;
            }
        }
    }

    int total_down = real + pad[PAD_DUMMY] + (d2_slot >= 0 && pad[d2_slot] ? 1 : 0);
    if (total_down == 3 && pad[PAD_DUMMY]) {
        down[PAD_DUMMY] = pad[PAD_DUMMY] = false;
    }

    for (int i = 0; i < IOS_FINGERS; i++) {
        r.f[i].flags = (down[i] ? 3 : 0) | i << 4;
        r.f[i].x = lx[i];
        r.f[i].y = ly[i];
        tips |= down[i] != pad_reported[i];
        was_down |= pad_reported[i];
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
        if (pad[i] && !pad_padded[i]) pad_dummy_since_ms = now;
        if (down[i] && !pad_reported[i]) stat_downs++;
        if (flips[i] >= 2 && down[i] == pad_reported[i]) pad_merged++;     // 漏掉一次完整的按放（極短的點擊）
        mask |= down[i] << i;
        pad_reported[i] = down[i];
        pad_padded[i] = pad[i];
        flips[i] = !pad[i] && (down[i] != t[i].down);   // 補送放開的那一指，按下還沒送（墊底格不計入真手指翻轉）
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
    pad_sent_seq++;
    return true;
}

bool usb_send_touch(const touch_t t[MAPPER_SLOTS], uint32_t now, uint8_t min_ms)
{
    if (ios) return send_pad(t, now, min_ms);
    joy_stalled = false;
    static bool reported[MAPPER_SLOTS], seen[MAPPER_SLOTS], lift[MAPPER_SLOTS];
    static uint16_t px[MAPPER_SLOTS], py[MAPPER_SLOTS];   // 首次按下的位置，排隊時不被後面的移動蓋掉
    static uint16_t lx[MAPPER_SLOTS], ly[MAPPER_SLOTS];   // 真的交給 TinyUSB 的位置
    static touch_report_t prev;
    static uint32_t prev_ms;
    if (!linked()) {
        memset(reported, 0, sizeof reported);
        memset(seen, 0, sizeof seen);
        memset(lift, 0, sizeof lift);
        memset(&prev, 0, sizeof prev);
        android_diag.mask = 0;
        return true;
    }
    touch_report_t r = {0};
    bool tips = false, was_down = false;
    uint8_t mask = 0, fingers = 0;
    for (int i = 0; i < MAPPER_SLOTS; i++) {
        if (t[i].down && !seen[i]) { px[i] = coord(t[i].x); py[i] = coord(t[i].y); }
        seen[i] = t[i].down;
        if (!t[i].down && reported[i]) lift[i] = true;
        // 原指還在手機上時即使已重按也先送一次原位放開，下一包才從新起點按下。
        bool down = t[i].down && !lift[i];
        if (!down && !reported[i]) continue;
        tips |= down != reported[i];
        was_down |= reported[i];
        r.c[r.count].tip = down;
        r.c[r.count].id = i;
        r.c[r.count].x = !down ? lx[i] : !reported[i] ? px[i] : coord(t[i].x);
        r.c[r.count].y = !down ? ly[i] : !reported[i] ? py[i] : coord(t[i].y);
        r.count++;
        if (down) { mask |= 1u << i; fingers++; }
    }
    if (!r.count) return true;
    if (mask && !memcmp(&r, &prev, sizeof r) && now - prev_ms < KEEPALIVE_MS) return true;
    if (!tips && now - prev_ms < min_ms) return true;
    if (!tud_hid_n_ready(ITF_TOUCH) || !tud_hid_n_report(ITF_TOUCH, RID_TOUCH, &r, sizeof r)) {
        // 短暫錯過 1～3 ms 的輪詢仍照常移動。更久時停止累積，避免恢復後一次送出大跳。
        joy_stalled = now - prev_ms >= 4;
        stat_busy++;
        return false;
    }
    if (was_down && now - prev_ms > stat_gap) stat_gap = now - prev_ms;
    if (reported[0] && !(mask & 1)) android_diag.joy_up++;
    if (was_down && !mask) android_diag.all_up++;
    if (fingers >= 3) android_diag.multi++;
    android_diag.mask = mask;
    for (int j = 0; j < r.count; j++) {
        int i = r.c[j].id;
        if (r.c[j].tip && !reported[i]) stat_downs++;
        reported[i] = r.c[j].tip;
        lift[i] = false;
        lx[i] = r.c[j].x;
        ly[i] = r.c[j].y;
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

#define IOS_ABS_MARGIN 64       // 留約 0.2%（3~4 px）安全邊距，防止在 iPad 上貼死底邊誤拉出 Dock 欄或右下角快速備忘錄
#define IOS_ABS_NUDGE  48       // 呼出時先微偏約 1.5 pt 再落定，破除 iOS「座標未變不喚醒／不移動圓點」
#define IOS_ABS_MIN_MS 2        // 純移動限最高 500Hz，預留一半以上端點頻寬給觸控板（邊按 WASD 走位邊舔包不斷觸）

static uint16_t abs_coord(float v)
{
    int32_t c = (int32_t)lroundf((v < 0 ? 0 : v > 1 ? 1 : v) * 32767);
    if (c < IOS_ABS_MARGIN) c = IOS_ABS_MARGIN;
    if (c > 32767 - IOS_ABS_MARGIN) c = 32767 - IOS_ABS_MARGIN;
    return (uint16_t)c;
}

bool usb_send_ios_cursor(bool active, uint32_t seq, uint8_t buttons, float x, float y, uint32_t now)
{
    static uint32_t seen_seq, prev_ms;
    static uint16_t sent_x = 16384, sent_y = 16384;
    static uint8_t sent_btn;
    static bool inited, nudge_pending;

    if (!ios) return true;
    if (!linked()) {
        inited = false;
        nudge_pending = false;
        sent_btn = 0;
        return true;
    }

    if (!active) {
        nudge_pending = false;
        if (!sent_btn) return true;
        const abs_mouse_report_t up = {0, sent_x, sent_y};
        if (!tud_hid_n_ready(0) || !tud_hid_n_report(0, RID_IOS_ABS, &up, sizeof up)) return false;
        sent_btn = 0;
        prev_ms = now;
        return true;
    }

    uint16_t tx = abs_coord(x), ty = abs_coord(y);
    buttons &= 0x07;
    if (seq != seen_seq) {
        seen_seq = seq;
        nudge_pending = true;
    }

    if (nudge_pending) {
        uint16_t nx = tx >= 16384 ? (uint16_t)(tx - IOS_ABS_NUDGE) : (uint16_t)(tx + IOS_ABS_NUDGE);
        if (inited && nx == sent_x && ty == sent_y)
            nx = tx >= 16384 ? (uint16_t)(tx - IOS_ABS_NUDGE * 2) : (uint16_t)(tx + IOS_ABS_NUDGE * 2);
        const abs_mouse_report_t r = {0, nx, ty};
        if (!tud_hid_n_ready(0) || !tud_hid_n_report(0, RID_IOS_ABS, &r, sizeof r)) return false;
        sent_btn = 0;
        sent_x = nx;
        sent_y = ty;
        inited = true;
        nudge_pending = false;
        prev_ms = now;
        return true;
    }

    bool moved = !inited || tx != sent_x || ty != sent_y;
    bool btn_changed = buttons != sent_btn;
    if (!moved && !btn_changed) return true;

    // 照 iOS 實測規則「先送新位置再按」：若座標與新按鍵同拍變化，先移到位、下一拍再按下
    uint8_t out_btn = (moved && (buttons & ~sent_btn)) ? sent_btn : buttons;
    if (out_btn == sent_btn && inited && (uint32_t)(now - prev_ms) < IOS_ABS_MIN_MS) return true;

    const abs_mouse_report_t r = {out_btn, tx, ty};
    if (!tud_hid_n_ready(0) || !tud_hid_n_report(0, RID_IOS_ABS, &r, sizeof r)) return false;
    sent_btn = out_btn;
    sent_x = tx;
    sent_y = ty;
    inited = true;
    prev_ms = now;
    return true;
}
