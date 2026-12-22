// S3-B：從 S3-A 接收鍵鼠狀態，按鍵位設定轉成觸控，經 USB 送給手機。
// 接線：B GPIO18(RX) <- A GPIO17(TX)，B GPIO17(TX) -> A GPIO18(RX)，GND 相連
// COM 口（2 Mbps）也接受同樣的 kmlink 幀：Windows 版從這裡送鍵鼠，不用 S3-A。S3-A 在線時優先。
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include "freertos/FreeRTOS.h"
#include "freertos/semphr.h"
#include "freertos/task.h"
#include "map_schedule.h"
#include "driver/uart.h"
#include "esp_log.h"
#include "esp_random.h"
#include "esp_system.h"
#include "hal/usb_wrap_ll.h"
#include "soc/rtc_cntl_reg.h"
#include "soc/usb_serial_jtag_reg.h"
#include "esp_timer.h"
#include "nvs_flash.h"
#include "applink.h"
#include "version.h"
#include "kmlink.h"
#include "mapper.h"
#include "ios_look.h"
#include "usb.h"
#include "usbid.h"
#include "web.h"

static const char *TAG = "touch";

typedef struct {
    uart_port_t port;
    kmlink_rx_t rx;
    kmlink_state_t state;
    uint32_t last_ms;
    uint32_t max_gap;               // 診斷：兩幀之間的最長間隔，讀取後歸零
    bool seen;
} source_t;

// 0 = S3-A（GPIO18），1 = COM 口（電腦程式，或測試時用電腦模擬輸入）。兩邊都有資料時用 A。
static source_t sources[2] = {{.port = UART_NUM_1}, {.port = UART_NUM_0}};
static volatile int8_t active_src = -1;     // 目前用哪個來源，-1 = 都沒有
static portMUX_TYPE src_lock = portMUX_INITIALIZER_UNLOCKED;

static SemaphoreHandle_t lock;              // 保護以下設定和映射狀態
static profile_t profile;
static uint8_t raw[PROFILE_MAX_LEN];        // 原始 profile，供 APP 讀回
static uint16_t raw_len;
static volatile uint8_t revision;           // 每寫入一次加一；開機時隨機，APP 和網頁看到變了就重新讀取
static volatile uint8_t writer;             // 最後是誰寫入的：EDIT_APP、EDIT_WEB，0 = 不知道
static mapper_t mapper;
static panel_map_t ext_map;                 // 外接顯示器鏡像時的座標換算（APP 通知，不存檔）
static bool ext_on;                         // 有用 ext_map；否則照 profile.rotation 佔滿整面
static hand_t hand;                         // 輪盤手勢模型（所有遊戲共用），mapper.hand 指向這裡
static uint8_t hand_raw[HAND_MAX_LEN];      // 原始格式，供網頁讀回
static uint16_t hand_raw_len;
static uint8_t joy_style = JOY_STYLE_DEFAULT; // 輪盤擬真風格（存在 NVS "keymap"/"joycfg"，預設 JOY_NATURAL）
static joy_tune_t joy_tune;                 // 輪盤擬真細調參數與延遲抬手設定
static volatile uint8_t joy_rev, joy_writer; // 輪盤參數版本與最後寫入者（供 APP 與網頁自動同步）
static bool edit_mode;
static uint8_t edit_src;                    // EDIT_APP | EDIT_WEB
static uint32_t web_edit_ms;                // 網頁最後一次要求保持編輯的時間
static volatile bool link_up;
static volatile uint8_t link_flags, link_diag;

static uint32_t now_ms(void) { return (uint32_t)(esp_timer_get_time() / 1000); }

// ---------------------------------------------------------------- 設定

static bool apply(const uint8_t *d, uint16_t len)
{
    static profile_t p;
    if (!profile_parse(d, len, &p)) return false;
    xSemaphoreTake(lock, portMAX_DELAY);
    profile = p;
    memcpy(raw, d, len);
    raw_len = len;
    mapper_release(&mapper);
    mapper.bag_open = 0;                    // 節點換了，背包狀態從「關閉」重新開始
    mapper.game_mode = true;
    xSemaphoreGive(lock);
    return true;
}

uint8_t app_on_set_profile(uint8_t source, const uint8_t *d, uint16_t len)
{
    if (!apply(d, len)) return 0;
    writer = source;
    revision++;
    nvs_handle_t h;
    esp_err_t err = nvs_open("keymap", NVS_READWRITE, &h);
    if (err == ESP_OK) {
        err = nvs_set_blob(h, "profile", d, len);
        if (err == ESP_OK) err = nvs_set_u8(h, "writer", source);
        if (err == ESP_OK) err = nvs_commit(h);
        nvs_close(h);
    }
    ESP_LOGI(TAG, "%s寫入鍵位：%u 個按鍵，存檔 %s", source == EDIT_WEB ? "網頁" : "APP ", profile.node_count, esp_err_to_name(err));
    return err == ESP_OK ? 1 : 2;
}

void app_profile_rev(uint8_t out[2]) { out[0] = revision; out[1] = writer; }

// ---------------------------------------------------------------- 輪盤手勢模型

static bool apply_hand(const uint8_t *d, uint16_t len)
{
    xSemaphoreTake(lock, portMAX_DELAY);
    bool ok = hand_parse(d, len, &hand);    // 不合法時 hand 不變；APP 和網頁可能同時寫，所以整段鎖住
    if (ok) {
        memcpy(hand_raw, d, len);
        hand_raw_len = len;
        mapper_release(&mapper);            // 正在走的那段可能指著舊模型的軌跡
    }
    xSemaphoreGive(lock);
    return ok;
}

uint8_t app_on_set_hand(uint8_t source, const uint8_t *d, uint16_t len)
{
    if (!apply_hand(d, len)) return 0;
    nvs_handle_t h;
    esp_err_t err = nvs_open("keymap", NVS_READWRITE, &h);
    if (err == ESP_OK) {
        err = nvs_set_blob(h, "hand", d, len);
        if (err == ESP_OK) err = nvs_commit(h);
        nvs_close(h);
    }
    ESP_LOGI(TAG, "%s寫入輪盤軌跡：%u 條推出、%u 條轉向，存檔 %s", source == EDIT_WEB ? "網頁" : "APP ", hand.n_push, hand.n_turn, esp_err_to_name(err));
    return err == ESP_OK ? 1 : 2;
}

uint16_t app_on_get_hand(uint8_t *buf, uint16_t max)
{
    xSemaphoreTake(lock, portMAX_DELAY);
    uint16_t n = hand.n && hand_raw_len <= max ? hand_raw_len : 0;
    memcpy(buf, hand_raw, n);
    xSemaphoreGive(lock);
    return n;
}

void app_hand_info(uint8_t out[5])
{
    xSemaphoreTake(lock, portMAX_DELAY);
    uint32_t id = hand.n ? hand.id : 0;
    out[4] = hand.n;
    xSemaphoreGive(lock);
    for (int i = 0; i < 4; i++) out[i] = id >> (8 * i);
}

static void load_hand(void)
{
    joy_rev = (uint8_t)esp_random();
    joy_tune = joy_preset_tune(joy_style);
    mapper_set_joy(&mapper, joy_style, joy_tune);
    static uint8_t buf[HAND_MAX_LEN];
    size_t len = sizeof buf;
    nvs_handle_t h;
    if (nvs_open("keymap", NVS_READONLY, &h) != ESP_OK) return;
    uint8_t jblob[10];
    size_t jlen = sizeof jblob;
    uint8_t js;
    if (nvs_get_blob(h, "joycfg", jblob, &jlen) == ESP_OK && (jlen == 10 || jlen == 8) && joy_style_valid(jblob[0])) {
        joy_style = jblob[0];
        joy_tune_t def = joy_preset_tune(joy_style);
        joy_tune = (joy_tune_t){
            .roam_pct = jblob[1], .angle_deg = jblob[2], .arc_pct = jblob[3],
            .speed_pct = jblob[4], .sprint_jitter = jblob[5],
            .hold_ms = (uint16_t)(jblob[6] | ((uint16_t)jblob[7] << 8)),
            .curve_algo = jlen == 10 ? jblob[8] : def.curve_algo,
            .speed_var = jlen == 10 ? jblob[9] : def.speed_var,
        };
        joy_tune_sanitize(&joy_tune);
        mapper_set_joy(&mapper, joy_style, joy_tune);
    } else if (nvs_get_u8(h, "joy", &js) == ESP_OK && joy_style_valid(js)) {
        joy_style = js;
        joy_tune = joy_preset_tune(js);
        mapper_set_joy(&mapper, joy_style, joy_tune);
    }
    bool ok = nvs_get_blob(h, "hand", buf, &len) == ESP_OK && apply_hand(buf, len);
    nvs_close(h);
    if (ok) ESP_LOGI(TAG, "已載入輪盤手勢：%u 條推出、%u 條轉向", hand.n_push, hand.n_turn);
}

void app_joy_rev(uint8_t out[2]) { out[0] = joy_rev; out[1] = joy_writer; }

void app_get_joy_cfg(uint8_t *style, uint16_t out[8])
{
    xSemaphoreTake(lock, portMAX_DELAY);
    *style = joy_style;
    out[0] = joy_tune.roam_pct;
    out[1] = joy_tune.angle_deg;
    out[2] = joy_tune.arc_pct;
    out[3] = joy_tune.speed_pct;
    out[4] = joy_tune.sprint_jitter;
    out[5] = joy_tune.hold_ms;
    out[6] = joy_tune.curve_algo;
    out[7] = joy_tune.speed_var;
    xSemaphoreGive(lock);
}

uint8_t app_set_joy_cfg(uint8_t source, uint8_t style, const uint16_t cfg[8])
{
    if (!joy_style_valid(style)) return 0;
    xSemaphoreTake(lock, portMAX_DELAY);
    joy_tune_t tn;
    if (cfg) {
        tn = (joy_tune_t){
            .roam_pct = cfg[0] > 255 ? 255 : (uint8_t)cfg[0],
            .angle_deg = cfg[1] > 255 ? 255 : (uint8_t)cfg[1],
            .arc_pct = cfg[2] > 255 ? 255 : (uint8_t)cfg[2],
            .speed_pct = cfg[3] > 255 ? 255 : (uint8_t)cfg[3],
            .sprint_jitter = cfg[4] > 255 ? 255 : (uint8_t)cfg[4],
            .hold_ms = cfg[5],
            .curve_algo = cfg[6] > 255 ? 255 : (uint8_t)cfg[6],
            .speed_var = cfg[7] > 255 ? 255 : (uint8_t)cfg[7],
        };
    } else {
        tn = joy_preset_tune(style);
        tn.hold_ms = joy_tune.hold_ms;
        if (style == JOY_CLASSIC) tn.sprint_jitter = joy_tune.sprint_jitter;
    }
    joy_tune_sanitize(&tn);
    joy_style = style;
    joy_tune = tn;
    mapper_set_joy(&mapper, style, tn);
    joy_writer = source;
    joy_rev++;
    xSemaphoreGive(lock);

    uint8_t blob[10] = {
        style, tn.roam_pct, tn.angle_deg, tn.arc_pct, tn.speed_pct, tn.sprint_jitter,
        (uint8_t)(tn.hold_ms & 0xFF), (uint8_t)(tn.hold_ms >> 8), tn.curve_algo, tn.speed_var,
    };
    nvs_handle_t h;
    esp_err_t err = nvs_open("keymap", NVS_READWRITE, &h);
    if (err == ESP_OK) {
        err = nvs_set_blob(h, "joycfg", blob, sizeof blob);
        if (err == ESP_OK) err = nvs_set_u8(h, "joy", style);
        if (err == ESP_OK) err = nvs_commit(h);
        nvs_close(h);
    }
    ESP_LOGI(TAG, "%s寫入輪盤設定 風格=%u 曲線=%u 游走=%u 偏角=%u 不規則=%u 速度=%u 變速=%u 斜跑=%u 延遲抬手=%ums，存檔 %s",
             source == EDIT_WEB ? "網頁" : "APP ", style, tn.curve_algo, tn.roam_pct, tn.angle_deg, tn.arc_pct, tn.speed_pct, tn.speed_var, tn.sprint_jitter, tn.hold_ms, esp_err_to_name(err));
    return err == ESP_OK ? 1 : 2;
}

static void load_profile(bool ios)
{
    static uint8_t buf[PROFILE_MAX_LEN];
    size_t len = sizeof buf;
    nvs_handle_t h;
    bool ok = false;
    if (nvs_open("keymap", NVS_READONLY, &h) == ESP_OK) {
        ok = nvs_get_blob(h, "profile", buf, &len) == ESP_OK && apply(buf, len);
        uint8_t w = 0;
        if (ok && nvs_get_u8(h, "writer", &w) == ESP_OK) writer = w;
        nvs_close(h);
    }
    revision = (uint8_t)esp_random();
    if (!ok) {
        profile.look_mode = ios ? LOOK_RELAY : LOOK_SINGLE;
        mapper.game_mode = false;      // 還沒設定鍵位時不輸出觸控
    }
    ESP_LOGI(TAG, "%s", ok ? "已載入鍵位" : "沒有鍵位，等待 APP 寫入");
}

// 輸出模式：0 = Android（觸控螢幕），1 = iOS（滑鼠+觸控板，手機要開縮放）。存在 NVS "usb"/"ios"，開機時套用
static bool load_ios(void)
{
    uint8_t v = 0;
    nvs_handle_t h;
    if (nvs_open("usb", NVS_READONLY, &h) == ESP_OK) {
        nvs_get_u8(h, "ios", &v);
        nvs_close(h);
    }
    return v == 1;
}

// 沿用 fresh 和 rename 的設定。新開關未設定時預設開，不在啟動時寫入 NVS。
static const char *const option_keys[ID_COUNT] = {
    [ID_SERIAL]="fresh", [ID_PRODUCT]="rename", [ID_MAKER]="maker",
    [ID_INTERFACE]="iface", [ID_REVISION]="revision", [ID_PAIR]="pair"
};

unsigned app_usb_options(void)
{
    nvs_handle_t h;
    esp_err_t err = nvs_open("usb", NVS_READONLY, &h);
    if (err == ESP_ERR_NVS_NOT_FOUND) return ID_BIT(ID_COUNT) - 1;
    if (err != ESP_OK) return 0;
    unsigned mask = 0;
    for (unsigned i = 0; i < ID_COUNT; ++i) {
        uint8_t v = 0;
        err = nvs_get_u8(h, option_keys[i], &v);
        if (err == ESP_ERR_NVS_NOT_FOUND || (err == ESP_OK && v == 1)) mask |= ID_BIT(i);
    }
    nvs_close(h);
    return mask;
}

bool app_set_usb_option(unsigned option, bool on)
{
    if (option >= ID_COUNT) return false;
    nvs_handle_t h;
    esp_err_t err = nvs_open("usb", NVS_READWRITE, &h);
    if (err == ESP_OK) {
        err = nvs_set_u8(h, option_keys[option], on);
        if (err == ESP_OK) err = nvs_commit(h);
        nvs_close(h);
    }
    return err == ESP_OK;
}

bool app_set_ios(bool on)
{
    nvs_handle_t h;
    esp_err_t err = nvs_open("usb", NVS_READWRITE, &h);
    if (err == ESP_OK) {
        err = nvs_set_u8(h, "ios", on);
        if (err == ESP_OK) err = nvs_commit(h);
        nvs_close(h);
    }
    ESP_LOGI(TAG, "輸出模式改為 %s，存檔 %s（重新開機後生效）", on ? "iOS" : "Android", esp_err_to_name(err));
    return err == ESP_OK;
}

// Windows 程式（COM 口文字指令）或 APP（USB 廠商請求）要求換模式；-1 = 沒有。主迴圈存檔後重新開機
static volatile int8_t want_mode = -1;
static volatile bool want_download;

void app_request_mode(bool ios) { want_mode = ios; }
void app_request_download(void) { want_download = true; }

// 進 ROM 下載模式（APP 燒錄）：USB 口從 TinyUSB（USB-OTG）換回內建的 USB-Serial-JTAG，
// 設「強制下載開機」再軟重啟，ROM 就從同一個 USB 口提供下載（作法同 Arduino 的 usb_persist_restart）
static void enter_download(void)
{
    ESP_LOGI(TAG, "APP 要求燒錄，重新開機進下載模式");
    xSemaphoreTake(lock, portMAX_DELAY);
    mapper_release(&mapper);
    xSemaphoreGive(lock);
    vTaskDelay(pdMS_TO_TICKS(50));
    usb_disconnect();
    vTaskDelay(pdMS_TO_TICKS(200));
    _usb_wrap_ll_enable_bus_clock(false);      // 關掉 USB-OTG 並保持重置（Arduino 的 periph_ll_disable_clk_set_rst）
    SYSTEM.perip_rst_en0.usb_rst = 1;
    CLEAR_PERI_REG_MASK(RTC_CNTL_USB_CONF_REG, RTC_CNTL_SW_HW_USB_PHY_SEL | RTC_CNTL_SW_USB_PHY_SEL | RTC_CNTL_USB_PAD_ENABLE);
    CLEAR_PERI_REG_MASK(USB_SERIAL_JTAG_CONF0_REG, USB_SERIAL_JTAG_PHY_SEL);
    SET_PERI_REG_MASK(USB_SERIAL_JTAG_CONF0_REG, USB_SERIAL_JTAG_USB_PAD_ENABLE);
    REG_WRITE(RTC_CNTL_OPTION1_REG, RTC_CNTL_FORCE_DOWNLOAD_BOOT);
    esp_restart();
}

static void apply_mode_request(void)
{
    if (want_download) enter_download();
    int8_t m = want_mode;
    if (m < 0) return;
    want_mode = -1;
    if (m == usb_ios()) { ESP_LOGI(TAG, "要求換成 %s，已經是了", m ? "iOS" : "Android"); return; }
    if (!app_set_ios(m)) return;
    xSemaphoreTake(lock, portMAX_DELAY);
    mapper_release(&mapper);
    xSemaphoreGive(lock);
    ESP_LOGI(TAG, "換輸出模式，重新開機");
    vTaskDelay(pdMS_TO_TICKS(100));
    usb_disconnect();
    vTaskDelay(pdMS_TO_TICKS(300));
    esp_restart();
}

// 觸控測試（2026-12-10，查 iOS 視角黏手）：電腦從 COM 口送「#KMTEST 間隔ms」，板子忽略鍵鼠，
// 用一根手指在手機直放座標從 (0.2, 0.5) 畫到 (0.8, 0.5)，同一段距離分別用 1000、300、100、50、25 ms 走完，
// 每筆先按住 150 ms、走完停 300 ms 再抬起、間隔 500 ms。位置每「間隔ms」才更新一次（模擬不同的回報率）。
// 手機上用 ios-latency 的 TouchProbe 看每筆實際收到的距離、移動時間和取樣頻率。
static const uint16_t TEST_MOVE_MS[] = {1000, 300, 100, 50, 25};
static volatile uint32_t test_start;
static volatile uint8_t test_step;          // 0 = 沒在測

static bool test_touch(uint32_t t, touch_t *f)
{
    for (int i = 0; i < (int)(sizeof TEST_MOVE_MS / sizeof TEST_MOVE_MS[0]); i++) {
        uint32_t d = TEST_MOVE_MS[i], len = 150 + d + 300 + 500;
        if (t >= len) { t -= len; continue; }
        f->y = .5f;
        f->down = t < 150 + d + 300;
        if (t < 150) f->x = .2f;
        else if (t < 150 + d) { uint32_t k = t - 150; k -= k % test_step; f->x = .2f + .6f * k / d; }
        else f->x = .8f;
        return true;
    }
    return false;
}

// 視角接力測試：「#KMLOOK 速度」= 1.5 秒內每 ms 往右多送「速度」點滑鼠位移（照鍵位的靈敏度、視角區域、接力規則），
// 手機上看接力時有沒有「沒有手指在動」的空檔。要接著 S3-A（鍵鼠在線）才會跑映射。
static volatile uint32_t look_test_start;
static volatile uint8_t look_test_v;
static uint16_t look_test_acc;

// COM 口（電腦）送來的文字指令，夾在 kmlink 幀之間：「#KMSET ios=0」或「#KMSET ios=1」，換行結尾。
// kmlink 幀裡剛好出現整行指令的機率可以忽略；其他 byte 一律丟掉
typedef struct { char buf[24]; uint8_t len; } cmd_rx_t;

static void cmd_feed(cmd_rx_t *c, uint8_t b)
{
    if (b == '#') { c->buf[0] = '#'; c->len = 1; return; }
    if (!c->len) return;
    if (b == '\n' || b == '\r') {
        c->buf[c->len] = 0;
        if (!strcmp(c->buf, "#KMSET ios=0")) app_request_mode(false);
        else if (!strcmp(c->buf, "#KMSET ios=1")) app_request_mode(true);
        else if (!strncmp(c->buf, "#KMTEST ", 8)) {
            int step = atoi(c->buf + 8);
            if (step >= 1 && step <= 50) { test_start = now_ms(); test_step = step; printf("#KMTEST 開始，每 %d ms 更新一次\n", step); }
        } else if (!strncmp(c->buf, "#KMLOOK ", 8)) {
            int v = atoi(c->buf + 8);
            if (v >= 1 && v <= 100) { look_test_start = now_ms(); look_test_v = v; printf("#KMLOOK 開始，每 ms %d 點\n", v); }
        }
        c->len = 0;
        return;
    }
    if (b < 0x20 || b > 0x7E || c->len >= sizeof c->buf - 1) { c->len = 0; return; }
    c->buf[c->len++] = b;
}

// iOS 墊底手指的位置（遊戲畫面比例，和鍵位同一個座標），存在 NVS "usb"/"dummy"（x 高 16 位、y 低 16 位）。
// 網頁上拖動「墊底」標記設定；預設遊戲畫面左半部上方空白邊緣（避開 0.50 左右半屏視角分界線、左上隊友欄與頂部中間通知中心）
static volatile uint16_t dummy_gx = 22938, dummy_gy = 655;
// iOS 開縮放三指防卡視角抬手檔位（0 關閉／12／18／28／45 ms，預設 0 關閉），存在 NVS "usb"/"retap"
static volatile uint8_t ios_retap_ms = IOS_LOOK_RETAP_DEFAULT;

static void load_dummy(void)
{
    uint32_t v;
    uint8_t r;
    nvs_handle_t h;
    if (nvs_open("usb", NVS_READONLY, &h) == ESP_OK) {
        if (nvs_get_u32(h, "dummy", &v) == ESP_OK) { dummy_gx = v >> 16; dummy_gy = v & 0xFFFF; }
        if (nvs_get_u8(h, "retap", &r) == ESP_OK && ios_look_retap_valid(r)) ios_retap_ms = r;
        nvs_close(h);
    }
}

void app_get_dummy(uint16_t *x, uint16_t *y) { *x = dummy_gx; *y = dummy_gy; }
uint8_t app_get_retap(void) { return ios_retap_ms; }

bool app_set_retap(uint8_t ms)
{
    if (!ios_look_retap_valid(ms)) return false;
    ios_retap_ms = ms;
    nvs_handle_t h;
    esp_err_t err = nvs_open("usb", NVS_READWRITE, &h);
    if (err == ESP_OK) {
        err = nvs_set_u8(h, "retap", ms);
        if (err == ESP_OK) err = nvs_commit(h);
        nvs_close(h);
    }
    ESP_LOGI(TAG, "iOS 三指防卡視角檔位 %u ms，存檔 %s", ms, esp_err_to_name(err));
    return err == ESP_OK;
}

bool app_set_dummy(uint16_t x, uint16_t y)
{
    dummy_gx = x;
    dummy_gy = y;
    nvs_handle_t h;
    esp_err_t err = nvs_open("usb", NVS_READWRITE, &h);
    if (err == ESP_OK) {
        err = nvs_set_u32(h, "dummy", (uint32_t)x << 16 | y);
        if (err == ESP_OK) err = nvs_commit(h);
        nvs_close(h);
    }
    ESP_LOGI(TAG, "墊底手指位置 %.3f, %.3f，存檔 %s", x / 65535.f, y / 65535.f, esp_err_to_name(err));
    return err == ESP_OK;
}

uint16_t app_on_get_profile(uint8_t *out, uint16_t max)
{
    xSemaphoreTake(lock, portMAX_DELAY);
    uint16_t n = raw_len <= max ? raw_len : 0;
    memcpy(out, raw, n);
    xSemaphoreGive(lock);
    return n;
}

// 需持有 lock
static void set_edit(uint8_t src)
{
    edit_src = src;
    bool on = src != 0;
    if (on == edit_mode) return;
    edit_mode = on;
    mapper_release(&mapper);
    mapper.game_mode = !on && raw_len;
    ESP_LOGI(TAG, "編輯模式 %s", on ? "開" : "關");
}

void app_on_edit(uint8_t source, bool on)
{
    xSemaphoreTake(lock, portMAX_DELAY);
    if (on && source == EDIT_WEB) web_edit_ms = now_ms();
    set_edit(on ? edit_src | source : edit_src & ~source);
    xSemaphoreGive(lock);
}

void app_touches(touch_t out[MAPPER_SLOTS])
{
    xSemaphoreTake(lock, portMAX_DELAY);
    memcpy(out, mapper.touch, sizeof mapper.touch);
    xSemaphoreGive(lock);
}

void app_on_rotation(uint8_t r)
{
    xSemaphoreTake(lock, portMAX_DELAY);
    if (profile.rotation != r || ext_on) { mapper_release(&mapper); profile.rotation = r; ext_on = false; }
    xSemaphoreGive(lock);
}

void app_on_panel(const uint8_t *d, uint16_t len)
{
    panel_map_t m;
    if (!panel_map_parse(d, len, &m)) return;
    xSemaphoreTake(lock, portMAX_DELAY);
    if (!ext_on || memcmp(&m, &ext_map, sizeof m)) { mapper_release(&mapper); ext_map = m; ext_on = true; }
    xSemaphoreGive(lock);
}

// 校準：依序在原始座標點一下，APP 看實際落在畫面哪裡。期間不送映射的觸點
#define PROBE_LEAD 40
#define PROBE_DOWN 50
#define PROBE_STEP 100
static struct { uint32_t start; uint8_t n; float x[4], y[4]; } probe;   // n = 0 沒在校準

void app_on_probe(const uint8_t *d, uint16_t len)
{
    if (!len || len % 4 || len > 16) return;
    xSemaphoreTake(lock, portMAX_DELAY);
    mapper_release(&mapper);
    for (int i = 0; i < len / 4; i++, d += 4) {
        probe.x[i] = (d[0] | d[1] << 8) / 65535.f;
        probe.y[i] = (d[2] | d[3] << 8) / 65535.f;
    }
    probe.start = now_ms();
    probe.n = len / 4;
    xSemaphoreGive(lock);
}

// 需持有 lock
static void probe_step(uint32_t now, touch_t panel[MAPPER_SLOTS])
{
    for (int i = 0; i < MAPPER_SLOTS; i++) panel[i].down = false;
    uint32_t t = now - probe.start;
    if ((int32_t)t < PROBE_LEAD) return;
    t -= PROBE_LEAD;
    if (t >= probe.n * PROBE_STEP) { probe.n = 0; mapper_release(&mapper); return; }    // 還按著的鍵重新按下
    int i = t / PROBE_STEP;
    panel[0] = (touch_t){.down = t % PROBE_STEP < PROBE_DOWN, .x = probe.x[i], .y = probe.y[i]};
}

uint8_t app_on_flags(void)
{
    return link_up | (link_flags & KMLINK_F_KEYBOARD ? 2 : 0) | (link_flags & KMLINK_F_MOUSE ? 4 : 0) |
           edit_mode << 3 | mapper.game_mode << 4 | (raw_len ? 32 : 0);
}

uint8_t app_on_diag(void) { return link_diag; }

// 懸浮窗在線時才能顯示游標。USB 傳輸在鎖外執行。
static bool cursor_requested;
static uint32_t cursor_request_ms;

void app_cursor_enable(bool on)
{
    xSemaphoreTake(lock, portMAX_DELAY);
    cursor_requested = on;
    cursor_request_ms = now_ms();
    xSemaphoreGive(lock);
}

void app_cursor_state(uint8_t out[5])
{
    xSemaphoreTake(lock, portMAX_DELAY);
    uint16_t x = mapper.cursor_x * 65535 + .5f, y = mapper.cursor_y * 65535 + .5f;
    out[0] = mapper.cursor_active ? ((mapper.touch[1].down || (mapper.mouse_buttons & 1)) ? 3 : 1) : 0;
    out[1] = x; out[2] = x >> 8;
    out[3] = y; out[4] = y >> 8;
    xSemaphoreGive(lock);
}

// ---------------------------------------------------------------- 接收

static void rx_task(void *arg)
{
    source_t *s = arg;
    uint8_t buf[64];
    cmd_rx_t cmd = {0};
    const bool from_pc = s == &sources[1];
    while (true) {
        int n = uart_read_bytes(s->port, buf, 1, portMAX_DELAY);      // 先等 1 byte，再取走已到的
        if (n <= 0) continue;
        size_t avail = 0;
        uart_get_buffered_data_len(s->port, &avail);
        if (avail > sizeof buf - 1) avail = sizeof buf - 1;
        if (avail) n += uart_read_bytes(s->port, buf + 1, avail, 0);
        for (int i = 0; i < n; i++) {
            if (from_pc) cmd_feed(&cmd, buf[i]);
            kmlink_state_t st;
            if (!kmlink_feed(&s->rx, buf[i], &st)) continue;
            portENTER_CRITICAL(&src_lock);
            uint32_t t = now_ms();
            if (s->seen && t - s->last_ms > s->max_gap) s->max_gap = t - s->last_ms;
            s->state = st;
            s->last_ms = t;
            s->seen = true;
            portEXIT_CRITICAL(&src_lock);
        }
    }
}

static void open_uart(source_t *s, int baud, int tx, int rx)
{
    const uart_config_t cfg = {
        .baud_rate = baud, .data_bits = UART_DATA_8_BITS, .parity = UART_PARITY_DISABLE,
        .stop_bits = UART_STOP_BITS_1, .flow_ctrl = UART_HW_FLOWCTRL_DISABLE, .source_clk = UART_SCLK_DEFAULT,
    };
    ESP_ERROR_CHECK(uart_driver_install(s->port, 1024, 0, 0, NULL, 0));
    ESP_ERROR_CHECK(uart_param_config(s->port, &cfg));
    ESP_ERROR_CHECK(uart_set_pin(s->port, tx, rx, UART_PIN_NO_CHANGE, UART_PIN_NO_CHANGE));
    // 一幀 22 byte：收到 22 byte 或線路空閒 2 個字元時間就立刻中斷，降低延遲
    ESP_ERROR_CHECK(uart_set_rx_full_threshold(s->port, KMLINK_FRAME_LEN));
    ESP_ERROR_CHECK(uart_set_rx_timeout(s->port, 2));
    xTaskCreatePinnedToCore(rx_task, "rx", 3072, s, 12, NULL, 1);
}

static bool get_input(kmlink_state_t *out, uint32_t now)
{
    bool ok = false;
    portENTER_CRITICAL(&src_lock);
    for (int i = 0; i < 2 && !ok; i++) {
        // rx_task 可能剛更新過時間，用有號數比較避免回繞
        if (sources[i].seen && (int32_t)(now - sources[i].last_ms) < KMLINK_TIMEOUT_MS) {
            *out = sources[i].state;
            ok = true;
            active_src = i;
        }
    }
    if (!ok) active_src = -1;
    portEXIT_CRITICAL(&src_lock);
    return ok;
}

// ---------------------------------------------------------------- 映射

static void report_keys(const kmlink_state_t *in, int32_t wheel)
{
    static uint8_t prev[32];
    for (int c = 4; c <= CODE_MOUSE_FORWARD; c++) {
        bool d = mapper_code_down(in, c), p = prev[c / 8] >> (c % 8) & 1;
        if (d == p) continue;
        prev[c / 8] ^= 1 << (c % 8);
        applink_key_event(c, d);
        web_key_event(c, d);
    }
    if (wheel) {
        applink_key_event(wheel > 0 ? CODE_WHEEL_UP : CODE_WHEEL_DOWN, true);
        web_key_event(wheel > 0 ? CODE_WHEEL_UP : CODE_WHEEL_DOWN, true);
    }
}

// iOS 只移動時最短 8 ms 送一次（約 125 次/秒，貼近 120 Hz 畫面；按下、抬起照樣立刻送）。
// 2026-12-10 實測：每 ms 都送時 iPhone 每幀收到 4 或 5 筆、轉動忽快忽慢；8 ms 搭配 3 步補位手感最接近 Android
#define IOS_TOUCH_MS 8
#ifndef TOUCH_MS_DEFAULT
#define TOUCH_MS_DEFAULT 0                  // 鍵位沒指定回報率時的最短間隔；2026-12-05 測過 4（250 次/秒），對卡頓沒有幫助
#endif

static volatile uint32_t loop_gap;          // 診斷：映射迴圈兩圈之間的最長間隔

// 同一把 lock 保護取樣與每秒快照。只統計耗時與觸點數，不記鍵值和座標。
typedef struct {
    uint32_t frames, late, joy, both, styles, joy_us, peak_us;
} map_stats_t;
static map_stats_t map_stats;
// 診斷（開機後累計，網頁「連線診斷」顯示）：鍵鼠輸入斷線次數、S3-A 重新開機次數、懸浮窗心跳中斷次數、最長斷線時間
static volatile uint32_t diag_drops, diag_a_boots, diag_app_gaps, diag_longest, diag_a_errors;

void app_diag(uint32_t out[6])
{
    out[0] = diag_drops; out[1] = diag_a_boots; out[2] = diag_app_gaps; out[3] = diag_longest;
    out[4] = sources[0].rx.crc_errors; out[5] = diag_a_errors;
}

static void map_task(void *arg)
{
    map_clock_t clock = {.wake = xTaskGetTickCount()};
    touch_t panel[MAPPER_SLOTS];
    uint32_t prev = now_ms(), down_ms = 0;
    uint8_t session = 0, a_errs = 0;
    bool have_session = false, enabled = false;
    ios_look_t ios_look = {0};
    while (true) {
        bool late = map_wait(&clock);
        uint32_t now = now_ms();
        if (now - prev > loop_gap) loop_gap = now - prev;
        prev = now;
        kmlink_state_t in = {0};
        bool up = get_input(&in, now);
        if (look_test_v) {
            if (now - look_test_start < 1500) look_test_acc += look_test_v;
            else { look_test_v = 0; printf("#KMLOOK 結束\n"); }
        }
        in.x += look_test_acc;                   // 測試結束後維持同一個偏移，不會多出位移

        xSemaphoreTake(lock, portMAX_DELAY);
        if (edit_src & EDIT_WEB && (int32_t)(now - web_edit_ms) > 3000) set_edit(edit_src & ~EDIT_WEB);   // 網頁關掉了
        uint32_t heard = now - cursor_request_ms;
        // iOS 的游標是系統指標，不用懸浮窗
        mapper.cursor_enabled = (usb_ios() || (cursor_requested && heard < 3000)) && raw_len && !edit_mode;
        if (enabled && !mapper.cursor_enabled && cursor_requested && heard >= 3000) diag_app_gaps++;
        enabled = mapper.cursor_enabled;
        if (!usb_ios() && (!cursor_requested || heard >= 10000)) mapper.cursor_on = false;   // 懸浮窗真的關了；短暫失聯只先藏起來
        if (up != link_up) {
            ESP_LOGI(TAG, "鍵鼠輸入%s", up ? "已連線" : "斷線，鬆開所有按鍵");
            link_up = up;
            if (!up) { diag_drops++; down_ms = now; }
            else if (now - down_ms > diag_longest && diag_drops) diag_longest = now - down_ms;
        }
        uint8_t errs = in.flags >> KMLINK_F_ERR_SHIFT;
        if (up && have_session && in.session != session) diag_a_boots++;
        else if (up && have_session) diag_a_errors += (uint8_t)(errs - a_errs) & 0x3F;
        if (up) { session = in.session; have_session = true; a_errs = errs; }
        link_flags = up ? in.flags : 0;
        link_diag = up ? in.diag : 0;
        int64_t map_begin = esp_timer_get_time();
        if (!up) {
            bool on = mapper.cursor_on;                  // 短暫斷線後游標還在，不用重按切換鍵
            mapper_release(&mapper);
            mapper.cursor_on = on;
            mapper.has_base = false;
            mapper.mouse_buttons = 0;
            ios_look = (ios_look_t){0};
        } else if (edit_mode) {
            uint8_t toggle = profile.toggle_code;
            profile.toggle_code = CODE_NONE;
            mapper.game_mode = false;
            int32_t w = mapper.mouse_wheel;
            mapper_step(&mapper, &profile, &in, now);
            profile.toggle_code = toggle;
            report_keys(&in, mapper.mouse_wheel - w);
            ios_look = (ios_look_t){0};
        } else if (usb_ios()) {
            bool relay = profile.look_mode == LOOK_RELAY;
            uint8_t r_ms = ios_retap_ms;
            ios_look_step(&ios_look, &mapper, &profile, &in, now, r_ms,
                          usb_ios_lift_settled(relay),
                          usb_ios_dummy_wait(now, ios_look_lead_for(r_ms)),
                          usb_ios_look_reported(relay),
                          usb_ios_pad_seq());
        } else {
            mapper.joy_wait = usb_android_joy_wait();
            mapper_step(&mapper, &profile, &in, now);
        }
        map_stats.frames++;
        map_stats.late += late;
        if (mapper.touch[0].down) {
            uint32_t us = (uint32_t)(esp_timer_get_time() - map_begin);
            map_stats.joy++;
            map_stats.both += mapper.touch[1].down || (profile.look_mode == LOOK_RELAY && mapper.touch[2].down);
            map_stats.styles |= 1u << mapper.joy_style;
            map_stats.joy_us += us;
            if (us > map_stats.peak_us) map_stats.peak_us = us;
        }
        if (usb_ios()) {                         // 墊底手指（網頁設定的位置，換算成手機直放座標；副墊底並列在旁）
            float gx0 = dummy_gx / 65535.f, gy0 = dummy_gy / 65535.f;
            float gx1 = gx0 >= 0.08f ? gx0 - 0.04f : gx0 + 0.04f;
            float dx0, dy0, dx1, dy1;
            mapper_to_panel(profile.rotation, gx0, gy0, &dx0, &dy0);
            mapper_to_panel(profile.rotation, gx1, gy0, &dx1, &dy1);
            usb_set_dummy_pair(dx0, dy0, dx1, dy1, profile.look_mode == LOOK_RELAY);
        }
        for (int i = 0; i < MAPPER_SLOTS; i++) {
            panel[i].down = mapper.touch[i].down;
            if (ext_on) panel_map_apply(&ext_map, mapper.touch[i].x, mapper.touch[i].y, &panel[i].x, &panel[i].y);
            else mapper_to_panel(profile.rotation, mapper.touch[i].x, mapper.touch[i].y, &panel[i].x, &panel[i].y);
        }
        // Android 不再當普通鼠標和鍵盤（多數遊戲不認），累積的位移直接丟掉；
        // iOS 游標期間由板端計算絕對座標並經絕對滑鼠送出（支援自訂呼出位置與線性游標靈敏度）
        bool pointer = usb_ios() && mapper.game_mode && mapper.cursor_active && !test_step && !probe.n;
        uint32_t cseq = mapper.cursor_seq;
        float cx = mapper.cursor_x, cy = mapper.cursor_y;
        uint8_t mb = pointer ? mapper.mouse_buttons : 0;
        mapper.mouse_dx = mapper.mouse_dy = mapper.mouse_wheel = 0;
        uint8_t min_ms = usb_ios() ? IOS_TOUCH_MS : profile.touch_ms ? profile.touch_ms : TOUCH_MS_DEFAULT;
        if (test_step) {                         // 觸控測試：只留一根腳本手指
            touch_t f;
            for (int i = 0; i < MAPPER_SLOTS; i++) panel[i].down = false;
            if (test_touch(now - test_start, &f)) { panel[0] = f; min_ms = 0; }
            else { test_step = 0; printf("#KMTEST 結束\n"); }
        }
        if (probe.n) { probe_step(now, panel); min_ms = 0; }
        xSemaphoreGive(lock);
        bool sent = usb_send_touch(panel, now, min_ms);
        if (usb_ios()) sent &= usb_send_ios_cursor(pointer, cseq, mb, cx, cy, now);
        usb_phone_watch(now, !sent);
    }
}

void app_main(void)
{
    puts(FW_TAG);
    esp_err_t err = nvs_flash_init();
    if (err == ESP_ERR_NVS_NO_FREE_PAGES || err == ESP_ERR_NVS_NEW_VERSION_FOUND) {
        ESP_ERROR_CHECK(nvs_flash_erase());
        err = nvs_flash_init();
    }
    ESP_ERROR_CHECK(err);
    lock = xSemaphoreCreateMutex();
    assert(lock);
    mapper_init(&mapper);
    mapper.offset_seed = (uint32_t)esp_timer_get_time();
    mapper.hand = &hand;
    const bool ios = load_ios();
    mapper.android_touch = !ios;
    load_profile(ios);
    load_hand();
    load_dummy();
    if (ios) {
        mapper.slot_limit = 6;              // iOS 觸控板 7 指，最後一格留給墊底手指（usb.c）
        // 接力交接拉長：iOS 新指的按下晚到，舊指太早放開時遊戲會短暫沒有視角手指，轉動一頓一頓（2026-12-09 實測黏手）
        mapper.relay_min = 20;
        mapper.relay_short = 30;
        mapper.relay_long = 45;
        // 重疊期間新指也跟著動：2026-12-10 TouchProbe 實測 iOS 的接力本身沒有空檔，但新指原地停 38–46 ms；
        // 遊戲若改跟最新按下的手指，這段轉動就丟了（模擬快甩只剩 52%），同步後 97%
        mapper.relay_follow = true;
        mapper.catchup_window = 3;          // 起步、換手累積的位移 3 步補完（原本 12 步，iOS 起步慢半拍）
        mapper.cursor_system = true;        // 遊戲游標用 AssistiveTouch 的系統指標（iPhone 上沒有 APP 畫游標）
    }
    usb_init(ios, app_usb_options());
    if (usb_fresh_serial()) ESP_LOGI(TAG, "USB 序號每次插電更換，這次是 %s（重啟原因 %d）", usb_fresh_serial(), esp_reset_reason());
    ESP_LOGI(TAG, "輸出模式：%s", ios ? "iOS（滑鼠+觸控板，手機要開「輔助使用 → 縮放」）" : "Android（觸控螢幕）");
    applink_start();
    open_uart(&sources[0], KMLINK_BAUD, 17, 18);
    // COM 口和 A 板線路一樣用 2 Mbps：Windows 程式從這裡送鍵鼠。開機前的 ROM、bootloader 訊息仍是 115200，
    // 之後的日誌（含下面的狀態行）都變成 2 Mbps，看日誌要用 idf.py monitor -b 2000000
    open_uart(&sources[1], KMLINK_BAUD, UART_PIN_NO_CHANGE, UART_PIN_NO_CHANGE);
    xTaskCreatePinnedToCore(map_task, "map", 4096, NULL, MAP_PRIORITY, NULL, 1);
    web_start();                            // 映射先跑起來，Wi-Fi 開機要一點時間

    uint16_t last_cuts = 0;
    uint32_t last_drops = 0, last_errors = 0;
    uint32_t last = 0;
    for (int tick = 0;; tick++) {
        vTaskDelay(pdMS_TO_TICKS(500));
        apply_mode_request();
        // 給 Windows 程式讀的狀態行（每 0.5 秒）：手機有沒有接上、APP 懸浮窗在不在、用哪個輸入來源、app_on_flags
        xSemaphoreTake(lock, portMAX_DELAY);
        bool app = cursor_requested && now_ms() - cursor_request_ms < 3000;
        uint8_t style = mapper.joy_style, look = profile.look_mode;
        map_stats_t stats = map_stats;
        if (!(tick & 1)) map_stats = (map_stats_t){0};
        xSemaphoreGive(lock);
        // ios=（2026-12 起）：輸出模式 0 Android、1 iOS，Windows 程式的「手機系統」按鈕用；舊版 Windows 程式只讀前四個欄位
        // fw=（2026-12-14 第 2 版起）：固件版本，見 version.h
        printf("#KM phone=%d app=%d src=%d flags=%u ios=%d fw=%lu\n", usb_mounted(), app, active_src, app_on_flags(), usb_ios(), (unsigned long)FW_BUILD);
        if (usb_ios()) usb_pad_dump();
        if (tick & 1) continue;
        uint32_t n = usb_touch_reports(), busy, gap, downs;
        usb_touch_stats(&busy, &gap, &downs);
        portENTER_CRITICAL(&src_lock);
        uint32_t in_gap = sources[0].max_gap;
        sources[0].max_gap = 0;
        portEXIT_CRITICAL(&src_lock);
        uint32_t lg = loop_gap;
        loop_gap = 0;
        // 有觸控時每秒一行，用來分辨卡頓出在哪一段：鍵鼠輸入 -> 映射 -> USB -> 手機
        if (n != last || busy) ESP_LOGI(TAG, "觸控 %lu 次/秒（限 %u ms），最長間隔 %lu ms，USB 忙 %lu，新按下 %lu｜鍵鼠幀最長間隔 %lu ms，CRC 錯 %lu｜映射迴圈最長 %lu ms",
                                (unsigned long)(n - last), usb_ios() ? IOS_TOUCH_MS : profile.touch_ms ? profile.touch_ms : TOUCH_MS_DEFAULT, (unsigned long)gap, (unsigned long)busy, (unsigned long)downs,
                                (unsigned long)in_gap, (unsigned long)sources[0].rx.crc_errors, (unsigned long)lg);
        uint16_t cuts = usb_phone_cuts();
        if (stats.joy || busy || n != last || cuts != last_cuts) {
            printf("#SCHED ms=%lu ios=%u style=%u styles=%lu look=%u frames=%lu late=%lu joy=%lu both=%lu avg_us=%lu peak_us=%lu done=%lu busy=%lu gap=%lu cuts=%u\n",
                   (unsigned long)now_ms(), usb_ios(), style, (unsigned long)stats.styles, look,
                   (unsigned long)stats.frames, (unsigned long)stats.late, (unsigned long)stats.joy,
                   (unsigned long)stats.both, (unsigned long)(stats.joy ? stats.joy_us / stats.joy : 0),
                   (unsigned long)stats.peak_us, (unsigned long)(n - last), (unsigned long)busy, (unsigned long)gap, cuts);
        }
        if (!usb_ios() && (n != last || busy || cuts != last_cuts || diag_drops != last_drops || diag_a_errors != last_errors)) {
            usb_android_diag_t d = usb_android_diag();
            // 只記成功交給 TinyUSB 的按放和累計數，方便與 A 板事件對時。沒有記錄按鍵內容或座標。
            printf("#TOUCH ms=%lu style=%u look=%u mask=%02x joy_up=%lu all_up=%lu multi=%lu cuts=%u drops=%lu boots=%lu errors=%lu busy=%lu\n",
                   (unsigned long)now_ms(), style, look, d.mask, (unsigned long)d.joy_up, (unsigned long)d.all_up,
                   (unsigned long)d.multi, cuts, (unsigned long)diag_drops, (unsigned long)diag_a_boots,
                   (unsigned long)diag_a_errors, (unsigned long)busy);
            last_drops = diag_drops;
            last_errors = diag_a_errors;
        }
        last_cuts = cuts;
        last = n;
    }
}
