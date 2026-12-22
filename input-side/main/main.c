// S3-A：USB Host 讀取鍵鼠（可經 Hub），把狀態經 UART 送給 S3-B。
// 骨架來自 ESP-IDF 官方範例 examples/peripherals/usb/host/hid（Unlicense / CC0-1.0）。
//
// 接線：A GPIO17(TX) -> B GPIO18(RX)，A GPIO18(RX) <- B GPIO17(TX)，GND 相連
#include <inttypes.h>
#include <string.h>
#include "freertos/FreeRTOS.h"
#include "freertos/queue.h"
#include "freertos/task.h"
#include "driver/gpio.h"
#include "driver/uart.h"
#include "esp_log.h"
#include "esp_random.h"
#include "esp_system.h"
#include "esp_timer.h"
#include "usb/hid_host.h"
#include "usb/hid_usage_keyboard.h"
#include "usb/usb_host.h"
#include "soc/usb_dwc_struct.h"
#include "hid_iface.h"
#include "iface_order.h"
#include "kmlink.h"
#include "usb_watch.h"

static const char *TAG = "input";

#define LINK_UART   UART_NUM_1
#define LINK_TX     17
#define LINK_RX     18
#define KB_FLG      4            // 一體板：鍵鼠口限流開關的過流旗標，低電位 = 過流（開發板上沒接，內部上拉讀到高）
#define MAX_IFACES  6            // 最多同時開幾個介面；真正的上限是 USB 通道

typedef struct {
    hid_host_device_handle_t handle;   // NULL = 空位
    uint8_t addr;                      // USB 地址：分辨是不是同一個設備的介面
    bool boot;                         // 標準的 Boot 鍵盤或鼠標；false = 靠報告描述符認出來的
    bool sure;                         // 設備的主介面；false = 附帶的，可能是從不送資料的假鍵盤、假鼠標
    bool started;
    bool recovering;                   // 只在 HID 任務停／啟動；拔出時連同槽位一起清除
    uint32_t error_ms;
    bool kbd, mouse;                   // 能用的是哪一種（一個介面可能兩種都有）
    bool seen_kbd, seen_mouse;         // 真的送過按鍵、移動
    hid_iface_t io;                    // 報告怎麼讀，見 hid_iface.h
    uint8_t mods, keys[6], buttons;
} iface_t;

static uint32_t now_ms(void) { return (uint32_t)(esp_timer_get_time() / 1000); }

static QueueHandle_t events;
static TaskHandle_t sender;
static portMUX_TYPE lock = portMUX_INITIALIZER_UNLOCKED;   // 保護以下狀態
static iface_t ifaces[MAX_IFACES];
static uint16_t acc_x, acc_y, acc_wheel;
static uint32_t mouse_reports;
static uint32_t last_input;
static volatile uint8_t usb_diag = KMLINK_D_TRYING;  // 舊版 S3-A 固定是 0，網頁／APP 靠這個認出舊固件
static uint8_t transfer_errors;              // 診斷：USB 傳輸錯誤次數，經 flags 高 6 位送給 S3-B

// ---------------------------------------------------------------- HID 報告

// 診斷（2026-12-09 iOS 測試：按住兩鍵時手指一起放開又按下）：鍵盤原始報告有變化、或 USB 傳輸出錯時，
// 從 COM 口印一行。內容只有按鍵碼。查完把 KBD_TRACE 改成 0。
#define KBD_TRACE 0
#if KBD_TRACE
static uint8_t trace_last[MAX_IFACES][8];
static uint32_t trace_same[MAX_IFACES];
#endif

static void on_input(iface_t *f, const uint8_t *d, size_t len)
{
#if KBD_TRACE
    const int fi = f - ifaces;
    if (f->kbd && len >= 8 && memcmp(trace_last[fi], d, 8)) {
        ESP_LOGI(TAG, "RAW 介面%d len=%u 重複%" PRIu32 " | %02X %02X | %02X %02X %02X %02X %02X %02X", fi, (unsigned)len,
                 trace_same[fi], d[0], d[1], d[2], d[3], d[4], d[5], d[6], d[7]);
        memcpy(trace_last[fi], d, 8);
        trace_same[fi] = 0;
    } else if (f->kbd && len >= 8) trace_same[fi]++;
#endif
    portENTER_CRITICAL(&lock);
    hid_state_t s = {.mods = f->mods, .buttons = f->buttons};
    memcpy(s.keys, f->keys, 6);
    if (hid_iface_input(&f->io, d, len, &s)) {
        f->buttons = s.buttons;
        acc_x += s.dx;
        acc_y += s.dy;
        acc_wheel += s.wheel;
        mouse_reports++;
        if (s.dx || s.dy || s.wheel || s.buttons) f->seen_mouse = true;
    }
    if (s.mods) f->seen_kbd = true;
    for (int k = 0; k < 6; k++) if (s.keys[k]) f->seen_kbd = true;
    if (s.dx || s.dy || s.wheel || s.buttons || s.mods || f->buttons || f->mods || memcmp(f->keys, s.keys, 6)) last_input = now_ms();
    f->mods = s.mods;
    memcpy(f->keys, s.keys, 6);
    portEXIT_CRITICAL(&lock);
}

static volatile bool room;                                // 有介面拔掉了，沒通道可開的可以再試
static bool recovery_pending;                             // 只由 HID 任務讀寫

static void free_iface(iface_t *f)
{
    portENTER_CRITICAL(&lock);
    *f = (iface_t){0};
    portEXIT_CRITICAL(&lock);
}

// 在 HID 驅動的任務裡執行，不能在這裡發 USB 控制請求
static void interface_cb(hid_host_device_handle_t h, const hid_host_interface_event_t event, void *arg)
{
    iface_t *f = arg;
    switch (event) {
    case HID_HOST_INTERFACE_EVENT_INPUT_REPORT: {
        if (f->handle != h || !f->started) return;
        uint8_t data[128];
        size_t len = 0;
        if (hid_host_device_get_raw_input_report_data(h, data, sizeof data, &len) != ESP_OK) return;
        on_input(f, data, len);
        break;
    }
    case HID_HOST_INTERFACE_EVENT_TRANSFER_ERROR: {
        // 先當成全部放開（避免卡鍵）；鍵盤設了 SET_IDLE 會定時重送目前狀態，按著的鍵約 100 ms 內自己回來
#if KBD_TRACE
        ESP_LOGW(TAG, "ERR 介面%d 傳輸錯誤，先全部放開", (int)(f - ifaces));
        memset(trace_last[f - ifaces], 0, 8);
#endif
        portENTER_CRITICAL(&lock);
        if (f->handle != h || !f->started) { portEXIT_CRITICAL(&lock); return; }
        f->mods = f->buttons = 0;
        memset(f->keys, 0, sizeof f->keys);
        transfer_errors++;
        f->error_ms = now_ms();
        f->recovering = recovery_pending = true;
        portEXIT_CRITICAL(&lock);
        break;
    }
    case HID_HOST_INTERFACE_EVENT_DISCONNECTED:
        if (f->handle != h) return;
        if (f->kbd || f->mouse) ESP_LOGI(TAG, "%s已拔出", f->kbd ? "鍵盤" : "鼠標");
        hid_host_device_close(h);
        free_iface(f);
        room = true;
        break;
    default:
        return;
    }
    xTaskNotifyGive(sender);
}

// 跟拔出事件在同一個 HID 任務內依序執行。10 ms 期間繼續處理其他鍵鼠，
// 既不把可能已釋放的 handle 留在佇列，也不會在新介面重用舊地址後重啟錯設備。
static TickType_t recover_inputs(void)
{
    if (!recovery_pending) return portMAX_DELAY;
    recovery_pending = false;
    uint32_t wait_ms = 10;
    for (int i = 0; i < MAX_IFACES; i++) {
        iface_t *f = &ifaces[i];
        portENTER_CRITICAL(&lock);
        hid_host_device_handle_t h = f->recovering && f->started ? f->handle : NULL;
        uint32_t elapsed = now_ms() - f->error_ms;
        portEXIT_CRITICAL(&lock);
        if (!h) continue;
        if (elapsed < 10) {
            if (10 - elapsed < wait_ms) wait_ms = 10 - elapsed;
            recovery_pending = true;
            continue;
        }
        ESP_LOGW(TAG, "設備 %u 傳輸錯誤，重啟 HID 介面，通道 %u/8", f->addr, s3_channels());
        esp_err_t err = hid_host_device_stop(h);
        if (err == ESP_OK) err = hid_host_device_start(h);
        if (err != ESP_OK) {
            ESP_LOGW(TAG, "設備 %u 恢復失敗：%s", f->addr, esp_err_to_name(err));
            hid_host_device_close(h);  // 成功時會回呼 DISCONNECTED 清掉這格
        }
        portENTER_CRITICAL(&lock);
        if (f->handle == h) f->recovering = false;
        portEXIT_CRITICAL(&lock);
    }
    return recovery_pending ? pdMS_TO_TICKS(wait_ms) : portMAX_DELAY;
}

static void hid_task(void *arg)
{
    for (;;) {
        esp_err_t err = hid_host_handle_events(recover_inputs());
        if (err != ESP_OK && err != ESP_ERR_TIMEOUT) {
            ESP_LOGE(TAG, "HID 事件錯誤：%s", esp_err_to_name(err));
            vTaskDelay(pdMS_TO_TICKS(10));
        }
    }
}

// ---------------------------------------------------------------- 設備連接

static void set_protocol(hid_host_device_handle_t h, bool boot)
{
    if (hid_class_request_set_protocol(h, boot ? HID_REPORT_PROTOCOL_BOOT : HID_REPORT_PROTOCOL_REPORT) != ESP_OK && boot)
        ESP_LOGW(TAG, "不接受 Boot 協議，改照描述符讀");
}

static bool setup_keyboard(hid_host_device_handle_t h, iface_t *f)
{
    size_t len = 0;
    const uint8_t *desc = hid_host_get_report_descriptor(h, &len);
    hid_iface_t io;
    const bool boot = hid_iface_boot_keyboard(&io, desc, len);
    if (!io.kbd && !io.mouse) return false;
    f->io = io;
    set_protocol(h, boot);
    if (!io.kbd) ESP_LOGI(TAG, "標稱鍵盤介面實際只有鼠標，改照鼠標描述符讀");
    else if (!boot) ESP_LOGI(TAG, "鍵盤照描述符讀（帶 Report ID%s）", io.mouse ? "，同一個介面也有鼠標" : "");
    // 每 100 ms（25 × 4 ms）重送一次目前狀態，不只在按鍵改變時才送：傳輸出錯被清掉的按鍵會自己恢復，
    // 不用放開重按。不支援的鍵盤會回錯誤，那就維持只在改變時送。
    if (io.kbd && hid_class_request_set_idle(h, 25, 0) != ESP_OK) hid_class_request_set_idle(h, 0, 0);
    return true;
}

static void setup_mouse(hid_host_device_handle_t h, iface_t *f)
{
    size_t len = 0;
    const uint8_t *desc = hid_host_get_report_descriptor(h, &len);
    hid_iface_t io;
    const bool boot = hid_iface_boot_mouse(&io, desc, len);
    f->io = io;
    set_protocol(h, boot);
    if (boot) ESP_LOGW(TAG, "看不懂鼠標描述符，改用 Boot 格式（側鍵不可用）");
    else ESP_LOGI(TAG, "鼠標：%u 鍵，X/Y %u 位，滾輪%s", io.layout.buttons.size, io.layout.x.size, io.layout.wheel.size ? "有" : "無");
}

// 開介面前後的共用資訊，給 iface_order.c 排次序
static void list_open(iface_info_t o[MAX_IFACES])
{
    portENTER_CRITICAL(&lock);
    for (int i = 0; i < MAX_IFACES; i++) {
        const iface_t *f = &ifaces[i];
        o[i] = (iface_info_t){.addr = f->addr, .used = f->handle, .boot = f->boot, .kbd = f->kbd, .mouse = f->mouse, .seen = f->seen_kbd || f->seen_mouse,
                              .real_kbd = f->kbd && (f->sure || f->seen_kbd), .real_mouse = f->mouse && (f->sure || f->seen_mouse)};
    }
    portEXIT_CRITICAL(&lock);
}

static iface_t *open_iface(hid_host_device_handle_t h, const hid_host_dev_params_t *p, bool boot, unsigned reserve)
{
    iface_t *f = NULL;
    portENTER_CRITICAL(&lock);
    for (int i = 0; i < MAX_IFACES && !f; i++) if (!ifaces[i].handle) f = &ifaces[i];
    if (f) *f = (iface_t){.handle = h, .addr = p->addr, .boot = boot, .sure = reserve == S3_RESERVE_NONE};
    portEXIT_CRITICAL(&lock);
    if (!f) return NULL;

    const hid_host_device_config_t cfg = {.callback = interface_cb, .callback_arg = f};
    s3_reserve_channels(reserve);
    esp_err_t err = hid_host_device_open(h, &cfg);
    s3_reserve_channels(S3_RESERVE_NONE);
    if (err == ESP_OK) return f;
    ESP_LOGW(TAG, "設備 %u 介面 %u 打不開：%s（可能 USB 通道不足）", p->addr, p->iface_num, esp_err_to_name(err));
    free_iface(f);
    return NULL;
}

static bool close_iface(iface_t *f, bool allow_duplicate)
{
    portENTER_CRITICAL(&lock);
    hid_host_device_handle_t h = f->handle;
    bool was_started = f->started;
    bool safe = h && !f->recovering && !f->seen_kbd && !f->seen_mouse && (!f->sure || allow_duplicate);
    if (safe) f->started = false;      // 讓位途中不再為舊端點排定恢復
    portEXIT_CRITICAL(&lock);
    if (!safe) return false;
    if (hid_host_device_close(h) != ESP_OK) {
        portENTER_CRITICAL(&lock);
        bool restart = was_started && f->handle == h;
        if (restart) f->started = true;
        portEXIT_CRITICAL(&lock);
        if (restart) hid_host_device_start(h);
        return false;
    }
    free_iface(f);
    ESP_LOGW(TAG, "USB 通道不夠，關掉一個沒用過的附帶介面，讓給真正的鍵鼠");
    return true;
}

// 還沒開的介面。報到後先不開，等 USB 安靜下來（同時插著的都認完）再照 iface_order.h 的次序開：
// 一來真正的鍵鼠先拿到通道，二來低速鍵盤一開始讀，同一個 Hub 上的低速鼠標就容易識別失敗（晶片一個時段只能發一次低速封包）
typedef struct { hid_host_device_handle_t handle; uint8_t addr, iface, proto, tries; bool boot, first, stuck; uint32_t at; } wait_t;   // stuck：沒有通道可開，等有空位
#define WAITS     12
static wait_t waits[WAITS];
static uint32_t last_connect;                              // 最後一次有介面報到
#define QUIET_MS  400       // 這麼久沒有新介面、也沒有設備還在識別，就開始開
#define WAIT_MAX  3000      // 有設備卡在識別時最多等這麼久
#define SETTLE_MS 2000      // 有標準介面的設備的其他介面，等 USB 安靜這麼久才看
#define OPEN_TRIES 3

static bool still_there(const wait_t *w)
{
    hid_host_dev_params_t p;
    return hid_host_device_get_params(w->handle, &p) == ESP_OK && p.addr == w->addr && p.iface_num == w->iface;
}

static void on_connected(hid_host_device_handle_t h)
{
    hid_host_dev_params_t p;
    if (hid_host_device_get_params(h, &p) != ESP_OK) return;
    last_connect = now_ms();
    room = true;
    const bool boot = p.sub_class == HID_SUBCLASS_BOOT_INTERFACE && (p.proto == HID_PROTOCOL_KEYBOARD || p.proto == HID_PROTOCOL_MOUSE);
    bool first = boot;
    wait_t *slot = NULL;
    for (int i = 0; i < WAITS; i++) {
        wait_t *w = &waits[i];
        if (w->handle && !still_there(w)) w->handle = NULL;   // 已拔出
        if (w->handle) first &= !w->boot || w->addr != p.addr;
        else if (!slot) slot = w;
    }
    for (int i = 0; i < MAX_IFACES; i++) first &= !ifaces[i].handle || !ifaces[i].boot || ifaces[i].addr != p.addr;
    if (!slot) { ESP_LOGW(TAG, "介面太多，略過"); return; }
    *slot = (wait_t){.handle = h, .addr = p.addr, .iface = p.iface_num, .proto = p.proto, .boot = boot, .first = first, .at = last_connect};
}

// 打開並設定好，先不開始讀。回傳 false = 打不開，下次再試
static bool open_one(const wait_t *w, unsigned reserve)
{
    const hid_host_dev_params_t p = {.addr = w->addr, .iface_num = w->iface};
    iface_t *f = open_iface(w->handle, &p, w->boot, reserve);
    if (!f) return false;
    if (w->boot) {
        if (w->proto == HID_PROTOCOL_KEYBOARD) {
            if (!setup_keyboard(w->handle, f)) {
                ESP_LOGI(TAG, "設備 %u 介面 %u 標稱 Boot 鍵盤但無鍵鼠欄位，略過並釋放通道", w->addr, w->iface);
                if (f->handle) { hid_host_device_close(w->handle); free_iface(f); }
                return true;
            }
        } else setup_mouse(w->handle, f);
    } else {
        iface_info_t o[MAX_IFACES], me = {.addr = w->addr};
        bool kbd, mouse;
        list_open(o);
        o[f - ifaces].used = false;                        // 自己不算
        iface_have(&me, o, MAX_IFACES, &kbd, &mouse);
        size_t len = 0;
        const uint8_t *desc = hid_host_get_report_descriptor(w->handle, &len);   // 驅動規定要先打開才能讀
        hid_iface_t io;
        if (!hid_iface_other(&io, desc, len, kbd, mouse)) {                      // 不是鍵鼠，把通道還回去
            if (f->handle) { hid_host_device_close(w->handle); free_iface(f); }
            return true;
        }
        f->io = io;
    }
    portENTER_CRITICAL(&lock);
    if (f->handle) { f->kbd = f->io.kbd; f->mouse = f->io.mouse; }               // 設定到一半被拔掉就不算
    portEXIT_CRITICAL(&lock);
    return true;
}

static void open_waiting(uint32_t now)
{
    usb_host_lib_info_t info;
    uint8_t addr[16];
    int n = 0;
    bool any = false, late = false;
    for (int i = 0; i < WAITS; i++) if (waits[i].handle) {
        any = true;
        if (room) { waits[i].stuck = false; waits[i].tries = 0; }
        late |= !waits[i].stuck && now - waits[i].at >= WAIT_MAX;
    }
    room = false;
    if (!any && !s3_pending_ports() && !s3_failed_ports()) return;
    if (usb_host_lib_info(&info) != ESP_OK || usb_host_device_addr_list_fill(sizeof addr, addr, &n) != ESP_OK) return;
    // Hub 可能剛在 Reset，連 EP0 都還沒有。不能只等 HID 報到才讓位。
    bool pending = s3_pending_ports() || info.num_devices > n;
    // Hub 讀狀態、HID 讀描述符都會短暫借用通道，不能因此關掉尚未移動的真鼠標。
    const s3_channel_load_t load = s3_channel_load();
    unsigned used = load.used - load.busy;
    if (used > S3_USB_CHANNELS - S3_RESERVE_PAIR) {
        iface_info_t o[MAX_IFACES];
        list_open(o);
        int v = iface_spare(o, MAX_IFACES, used, pending || s3_failed_ports());
        if (v >= 0) close_iface(&ifaces[v], false);
    }
    if (!any || (!late && (now - last_connect < QUIET_MS || pending))) return;

    bool skip[WAITS] = {0};
    while (true) {
        iface_info_t w[WAITS], o[MAX_IFACES];
        int best = -1, rank = 9;
        for (int i = 0; i < WAITS; i++) w[i] = (iface_info_t){.addr = waits[i].addr, .used = waits[i].handle, .boot = waits[i].boot, .first = waits[i].first,
                                                              .kbd = waits[i].boot && waits[i].proto == HID_PROTOCOL_KEYBOARD,
                                                              .mouse = waits[i].boot && waits[i].proto == HID_PROTOCOL_MOUSE};
        list_open(o);
        for (int i = 0; i < WAITS; i++) {
            if (!w[i].used || skip[i]) continue;
            int r = iface_rank(w, WAITS, i, o, MAX_IFACES);
            if (r < 0) { waits[i].handle = NULL; continue; }
            // 補缺端點反覆打不開時等到有空位再試，不為它關掉另一個主介面。
            if (waits[i].stuck && (iface_victim(&w[i], r, o, MAX_IFACES) < 0 ||
                                   iface_reserve(&w[i], r, o, MAX_IFACES, false) == S3_RESERVE_EP0)) continue;
            if (r < rank && (r < 3 || now - last_connect >= SETTLE_MS)) { best = i; rank = r; }
        }
        if (best < 0) break;
        wait_t *l = &waits[best];
        skip[best] = true;
        if (!still_there(l)) { l->handle = NULL; continue; }
        const int v = iface_victim(&w[best], rank, o, MAX_IFACES);
        const bool enumerating = s3_pending_ports() != 0;
        const unsigned reserve = iface_reserve(&w[best], rank, o, MAX_IFACES, pending || enumerating || s3_failed_ports());
        const s3_channel_load_t before = s3_channel_load();
        if (before.busy && !s3_has_room(before.used, reserve)) continue;
        if (rank >= 2 && (enumerating || !s3_has_room(before.used, reserve))) {
            // 通道不足且另一件同類設備確實送過資料時，才用沒用過的重複介面交換。
            if (v >= 0 && !enumerating && close_iface(&ifaces[v], true)) skip[best] = false;
            continue;
        }
        if (open_one(l, reserve)) { l->handle = NULL; continue; }
        // 檢查和實際佔用之間可能剛好有 EP0 開始傳輸。短暫滿載不消耗重試次數。
        const s3_channel_load_t after = s3_channel_load();
        if (after.busy && !s3_has_room(after.used, reserve)) continue;
        // 補缺時可能剛好有另一口開始枚舉。這次打不開也不犧牲原有的主介面。
        if (reserve != S3_RESERVE_EP0 && v >= 0 && close_iface(&ifaces[v], rank >= 2)) skip[best] = false;
        else if (++l->tries >= OPEN_TRIES) l->stuck = true;
    }

    for (int i = 0; i < MAX_IFACES; i++) {                 // 全部設定好才一起開始讀
        iface_t *f = &ifaces[i];
        hid_host_device_handle_t h = f->handle;
        if (!h || f->started) continue;
        f->started = true;
        esp_err_t err = hid_host_device_start(h);
        ESP_LOGI(TAG, "設備 %u：%s %s%s%s", f->addr, f->kbd && f->mouse ? "鍵盤＋鼠標" : f->kbd ? "鍵盤" : "鼠標",
                 err == ESP_OK ? "就緒" : esp_err_to_name(err), f->boot ? "" : "（非 Boot）", f->sure ? "" : "（附帶介面）");
        if (err == ESP_OK || !f->handle) continue;
        hid_host_device_close(h);                          // 收不到報告就不算接上，交給 watch_usb 重試
        free_iface(f);
    }
}

static void device_cb(hid_host_device_handle_t h, const hid_host_driver_event_t event, void *arg)
{
    if (event == HID_HOST_DRIVER_EVENT_CONNECTED && xQueueSend(events, &h, 0) != pdTRUE)
        ESP_LOGW(TAG, "鍵鼠介面報到佇列已滿");
}

static void usb_lib_task(void *arg)
{
    const usb_host_config_t cfg = {.intr_flags = ESP_INTR_FLAG_LEVEL1};
    ESP_ERROR_CHECK(usb_host_install(&cfg));
    xTaskNotifyGive(arg);
    while (true) {
        uint32_t flags;
        usb_host_lib_handle_events(portMAX_DELAY, &flags);
    }
}

// ---------------------------------------------------------------- 認不到鍵鼠時自動重試

static usb_host_client_handle_t client;                    // 只用來看接了哪些設備，鍵鼠還是 HID 驅動在管
static RTC_NOINIT_ATTR uint32_t restarts;                   // 為了救 USB 連續重新開機幾次；斷電後是亂數，所以高位放標記
#define RESTART_MARK 0x55534200u
#define RESTART_MAX  3

static void client_cb(const usb_host_client_event_msg_t *msg, void *arg) {}

// 用 --wrap 接在 USB 主機任務裡，簽名和 ESP-IDF 5.5.1 usbh.h 一致。
esp_err_t usbh_dev_get_info(usb_device_handle_t dev, usb_device_info_t *info);
esp_err_t __real_usbh_dev_set_config_desc(usb_device_handle_t dev, const usb_config_desc_t *cfg);
esp_err_t __wrap_usbh_dev_set_config_desc(usb_device_handle_t dev, const usb_config_desc_t *cfg)
{
    // 略過擴展塢自帶的讀卡器、網卡等，避免額外的枚舉、控制請求和裝置資源。
    // 在這裡回錯誤，驅動就照識別失敗處理：關掉那個口、還回通道。官方的過濾回呼不會還，所以不用它。
    // 直接插在 USB 口上的不略過，才說得出「不是鍵盤或鼠標」
    usb_device_info_t info;
    if (usbh_dev_get_info(dev, &info) == ESP_OK && info.parent.dev_hdl) {
        usb_device_info_t parent = {0};
        usbh_dev_get_info(info.parent.dev_hdl, &parent);
        ESP_LOGI(TAG, "Hub %u 第 %u 口 → 設備 %u，%s，通道 %u/8", parent.dev_addr, info.parent.port_num,
                 info.dev_addr, info.speed == USB_SPEED_LOW ? "LS" : "FS", s3_channels());
        if (!usb_config_useful((const uint8_t *)cfg, cfg->wTotalLength) &&
            s3_skip_port(info.parent.dev_hdl, info.parent.port_num)) return ESP_ERR_NOT_SUPPORTED;
    }
    usb_config_trim((uint8_t *)cfg, cfg->wTotalLength);      // cfg 是驅動收資料用的緩衝區，下一行才複製走
    return __real_usbh_dev_set_config_desc(dev, cfg);
}

static void look(usb_seen_t *s)
{
    *s = (usb_seen_t){.conn = USB_DWC.hprt_reg.prtconnsts,
                      .over = !gpio_get_level(KB_FLG) || s3_hub_overcurrent()};
    bool busy = false;
    portENTER_CRITICAL(&lock);
    for (int i = 0; i < MAX_IFACES; i++) {
        const iface_t *f = &ifaces[i];
        if (!f->handle) continue;
        s->kbd |= f->kbd && (f->sure || f->seen_kbd);
        s->mouse |= f->mouse && (f->sure || f->seen_mouse);
        busy |= f->mods || f->buttons;
        for (int k = 0; k < 6; k++) busy |= f->keys[k];
    }
    if (busy) last_input = now_ms();
    uint32_t active = last_input;
    portEXIT_CRITICAL(&lock);
    s->idle = now_ms() - active > 2000;

    usb_host_lib_info_t info;
    uint8_t addr[16];
    int n = 0;
    if (usb_host_lib_info(&info) != ESP_OK || usb_host_device_addr_list_fill(sizeof addr, addr, &n) != ESP_OK) return;
    s->fails = s3_failed_ports();
    s->pending = s3_pending_ports();
    s->devices = info.num_devices;
    s->ready = n;
    for (int i = 0; i < n; i++) {
        usb_device_handle_t d;
        const usb_device_desc_t *desc;
        if (usb_host_device_open(client, addr[i], &d) != ESP_OK) continue;
        if (usb_host_get_device_descriptor(d, &desc) == ESP_OK && desc->bDeviceClass == USB_CLASS_HUB) s->hubs++;
        usb_host_device_close(client, d);
    }
}

static int device_count(void)
{
    usb_host_lib_info_t info;
    return usb_host_lib_info(&info) == ESP_OK ? info.num_devices : 0;
}

// 等於幫用戶拔插一次。5V 是板子直接接的，關不掉；這裡是讓 USB 口斷開再連，Hub 和鍵鼠會重新報到
static void reconnect(void)
{
    memset(waits, 0, sizeof waits);
    if (device_count()) {
        ESP_LOGW(TAG, "鍵鼠識別不完整，重新連接 USB 口");
        usb_host_lib_set_root_port_power(false);
        for (int i = 0; i < 40 && device_count(); i++) vTaskDelay(pdMS_TO_TICKS(50));
        vTaskDelay(pdMS_TO_TICKS(300));
        for (int i = 0; i < 20 && !device_count(); i++) {
            if (usb_host_lib_set_root_port_power(true) == ESP_OK) return;
            vTaskDelay(pdMS_TO_TICKS(50));
        }
        restarts = RESTART_MARK;                           // 口已經關了，一定要重新開機
    } else if ((restarts & 0xFF) >= RESTART_MAX) return;
    // 有東西接著，驅動卻一個設備都沒有登記：這時關電源會讓驅動當掉，直接重新開機
    ESP_LOGW(TAG, "USB 驅動沒有反應，重新開機");
    restarts++;
    esp_restart();
}

// 上次是電壓不足重啟的：開機後這麼久都說「耗電太大」。鍵鼠帶不動時板子會反覆重啟、鍵鼠燈一直閃，用戶看不到原因
#define BROWNOUT_SHOW_MS 20000

static volatile bool hide_doubtful;   // 有設備識別失敗時，沒送過資料的附帶介面不算接上，不然 APP 會說鼠標正常

static void watch_usb(void)
{
    static const char *const WHY[] = {"", "USB 口沒有設備（沒插、沒有電或轉接頭不通）", "正在識別", "設備識別失敗，自動重試中", "只認到 Hub，上面沒有鍵鼠",
                                      "認到設備，但不是鍵盤或鼠標", "設備太多，USB 通道用完", "過流", "正常"};
    static usb_watch_t w;
    static uint32_t last;
    if (now_ms() - last < 250) return;
    last = now_ms();
    usb_host_client_handle_events(client, 0);
    usb_seen_t s;
    look(&s);
    const s3_channel_load_t load = s3_channel_load();
    s.channels = load.used;
    uint8_t d;
    hide_doubtful = s.devices > s.ready || s.fails;
    bool again = usb_watch(&w, &s, last, &d);
    if (d != KMLINK_D_OK && last < BROWNOUT_SHOW_MS && esp_reset_reason() == ESP_RST_BROWNOUT) d = KMLINK_D_OVERCURRENT;
    static uint8_t last_channels, last_fails, last_waiting;
    if (d != usb_diag || s.channels != last_channels || s.fails != last_fails || load.waiting != last_waiting) {
        ESP_LOGI(TAG, "USB 狀態：%s（設備 %u、完成 %u、失敗 %u、Hub %u、通道 %u/8）常駐 %u、EP0 忙 %u 未綁 %u 等待 %u",
                 WHY[d], s.devices, s.ready, s.fails, s.hubs, load.used, load.fixed, load.busy, load.parked, load.waiting);
        last_waiting = load.waiting;
        last_channels = s.channels;
        last_fails = s.fails;
        usb_diag = d;
    }
    if (s.kbd || s.mouse) restarts = RESTART_MARK;
    if (again) reconnect();
}

// ---------------------------------------------------------------- 發送

static void snapshot(kmlink_state_t *s)
{
    int n = 0;
    s->mods = s->buttons = s->flags = 0;
    memset(s->keys, 0, sizeof s->keys);
    portENTER_CRITICAL(&lock);
    for (int i = 0; i < MAX_IFACES; i++) {
        const iface_t *f = &ifaces[i];
        if (!f->handle) continue;
        if (f->kbd && (f->sure || f->seen_kbd || !hide_doubtful)) s->flags |= KMLINK_F_KEYBOARD;
        if (f->mouse && (f->sure || f->seen_mouse || !hide_doubtful)) s->flags |= KMLINK_F_MOUSE;
        s->mods |= f->mods;
        s->buttons |= f->buttons;
        for (int k = 0; k < 6 && n < 6; k++) if (f->keys[k]) s->keys[n++] = f->keys[k];
    }
    s->flags |= transfer_errors << KMLINK_F_ERR_SHIFT;
    s->diag = usb_diag;
    s->x = acc_x;
    s->y = acc_y;
    s->wheel = acc_wheel;
    portEXIT_CRITICAL(&lock);
}

static void sender_task(void *arg)
{
    kmlink_state_t s = {.session = (uint8_t)esp_random()};
    uint8_t frame[KMLINK_FRAME_LEN];
    while (true) {
        ulTaskNotifyTake(pdTRUE, pdMS_TO_TICKS(KMLINK_KEEPALIVE_MS));   // 有新報告立刻送，否則送保活
        snapshot(&s);
        s.seq++;
        kmlink_encode(&s, frame);
        uart_write_bytes(LINK_UART, frame, sizeof frame);
    }
}

// 診斷：USB 根端口狀態改變時輸出，用來區分「沒供電／數據線沒通」和「枚舉失敗」
static void log_port(void)
{
    static uint32_t prev = UINT32_MAX;
    const usb_dwc_hprt_reg_t r = {.val = USB_DWC.hprt_reg.val};
    uint32_t key = r.prtpwr << 4 | r.prtconnsts << 3 | r.prtena << 2 | r.prtlnsts;
    if (key == prev) return;
    prev = key;
    ESP_LOGI(TAG, "USB端口：供電位=%d 已連接=%d 已啟用=%d D+=%d D-=%d 速率=%d", (int)r.prtpwr, (int)r.prtconnsts,
             (int)r.prtena, (int)(r.prtlnsts & 1), (int)(r.prtlnsts >> 1), (int)r.prtspd);
}

// 鍵鼠口過流：限流開關會自己限流並在解除後恢復，這裡只負責提示
static void log_overcurrent(void)
{
    static int prev = 1;
    int now = gpio_get_level(KB_FLG);
    if (now == prev) return;
    prev = now;
    if (!now) ESP_LOGW(TAG, "鍵鼠口過流（超過 1A 或短路），已自動限流；請拔掉耗電大的設備或改用帶電源的 Hub");
    else ESP_LOGI(TAG, "鍵鼠口過流已解除");
}

// 經 COM 口輸出狀態，方便不接 S3-B 時單獨測試
static void log_task(void *arg)
{
    kmlink_state_t now, prev = {0};
    uint32_t last_reports = 0;
    uint16_t last_x = 0, last_y = 0;
    for (int tick = 1;; tick++) {
        vTaskDelay(pdMS_TO_TICKS(10));
        snapshot(&now);
        if (now.mods != prev.mods || now.buttons != prev.buttons || memcmp(now.keys, prev.keys, 6))
            ESP_LOGI(TAG, "修飾鍵 %02X  按鍵 %02X %02X %02X %02X %02X %02X  鼠標鍵 %02X", now.mods, now.keys[0],
                     now.keys[1], now.keys[2], now.keys[3], now.keys[4], now.keys[5], now.buttons);
        prev = now;
        if (tick % 100) continue;
        log_port();
        log_overcurrent();
        uint32_t n = mouse_reports;
        if (n != last_reports)
            ESP_LOGI(TAG, "鼠標 %" PRIu32 " Hz  位移 (%d, %d)", n - last_reports,
                     (int16_t)(now.x - last_x), (int16_t)(now.y - last_y));
        last_reports = n;
        last_x = now.x;
        last_y = now.y;
    }
}

void app_main(void)
{
    const uart_config_t uart = {
        .baud_rate = KMLINK_BAUD,
        .data_bits = UART_DATA_8_BITS,
        .parity = UART_PARITY_DISABLE,
        .stop_bits = UART_STOP_BITS_1,
        .flow_ctrl = UART_HW_FLOWCTRL_DISABLE,
        .source_clk = UART_SCLK_DEFAULT,
    };
    ESP_ERROR_CHECK(uart_driver_install(LINK_UART, 256, 0, 0, NULL, 0));
    ESP_ERROR_CHECK(uart_param_config(LINK_UART, &uart));
    ESP_ERROR_CHECK(uart_set_pin(LINK_UART, LINK_TX, LINK_RX, UART_PIN_NO_CHANGE, UART_PIN_NO_CHANGE));

    const gpio_config_t flg = {.pin_bit_mask = 1ULL << KB_FLG, .mode = GPIO_MODE_INPUT, .pull_up_en = GPIO_PULLUP_ENABLE};
    ESP_ERROR_CHECK(gpio_config(&flg));

    events = xQueueCreate(16, sizeof(hid_host_device_handle_t));
    assert(events);
    // USB 在核心 0，發送在核心 1，互不搶佔
    xTaskCreatePinnedToCore(sender_task, "sender", 3072, NULL, 10, &sender, 1);
    xTaskCreatePinnedToCore(log_task, "log", 3072, NULL, 1, NULL, 1);
    xTaskCreatePinnedToCore(usb_lib_task, "usb_lib", 4096, xTaskGetCurrentTaskHandle(), 9, NULL, 0);
    ulTaskNotifyTake(pdTRUE, portMAX_DELAY);

    const hid_host_driver_config_t hid = {
        .create_background_task = false,
        .callback = device_cb,
    };
    ESP_ERROR_CHECK(hid_host_install(&hid));
    ESP_ERROR_CHECK(xTaskCreatePinnedToCore(hid_task, "USB HID Host", 4096, NULL, 10, NULL, 0) == pdPASS ? ESP_OK : ESP_ERR_NO_MEM);
    ESP_LOGI(TAG, "等待鍵鼠接入");
    if (esp_reset_reason() == ESP_RST_BROWNOUT) ESP_LOGW(TAG, "剛才電壓不足重啟了：換 5V 2A 的充電頭，或用帶電源的 Hub");

    const usb_host_client_config_t cc = {.max_num_event_msg = 10, .async = {.client_event_callback = client_cb}};
    ESP_ERROR_CHECK(usb_host_client_register(&cc, &client));
    if (esp_reset_reason() != ESP_RST_SW || (restarts & ~0xFFu) != RESTART_MARK) restarts = RESTART_MARK;

    hid_host_device_handle_t h;
    while (true) {
        if (xQueueReceive(events, &h, pdMS_TO_TICKS(50))) on_connected(h);
        else {
            open_waiting(now_ms());
            watch_usb();
        }
    }
}
