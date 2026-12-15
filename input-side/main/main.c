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
#include "kmlink.h"
#include "usb_watch.h"

static const char *TAG = "input";

#define LINK_UART   UART_NUM_1
#define LINK_TX     17
#define LINK_RX     18
#define KB_FLG      4            // 一體板：鍵鼠口限流開關的過流旗標，低電位 = 過流（開發板上沒接，內部上拉讀到高）
#define MAX_IFACES  4            // S3 只有 8 個 USB 通道，接 Hub 後最多也就夠開這些介面

typedef struct {
    hid_host_device_handle_t handle;   // NULL = 空位
    uint8_t addr;                      // USB 地址：分辨是不是同一個設備的介面
    bool boot;                         // 標準的 Boot 鍵盤或鼠標；false = 靠報告描述符認出來的
    bool kbd, mouse;                   // 能用的是哪一種，收得到報告後才設（一個介面可能兩種都有）
    hid_iface_t io;                    // 報告怎麼讀，見 hid_iface.h
    uint8_t mods, keys[6], buttons;
} iface_t;

typedef struct {
    enum { EV_CONNECTED, EV_RECOVER } type;
    hid_host_device_handle_t handle;
} event_t;

static uint32_t now_ms(void) { return (uint32_t)(esp_timer_get_time() / 1000); }

static QueueHandle_t events;
static TaskHandle_t sender;
static portMUX_TYPE lock = portMUX_INITIALIZER_UNLOCKED;   // 保護以下狀態
static iface_t ifaces[MAX_IFACES];
static uint16_t acc_x, acc_y, acc_wheel;
static uint32_t mouse_reports;
static volatile uint8_t usb_diag;            // KMLINK_D_*，見 watch_usb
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
    }
    f->mods = s.mods;
    memcpy(f->keys, s.keys, 6);
    portEXIT_CRITICAL(&lock);
}

static void release_keys(iface_t *f)
{
    portENTER_CRITICAL(&lock);
    f->mods = f->buttons = 0;
    memset(f->keys, 0, sizeof f->keys);
    portEXIT_CRITICAL(&lock);
}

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
        uint8_t data[64];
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
        release_keys(f);
        portENTER_CRITICAL(&lock);
        transfer_errors++;
        portEXIT_CRITICAL(&lock);
        const event_t ev = {EV_RECOVER, h};
        xQueueSend(events, &ev, 0);
        break;
    }
    case HID_HOST_INTERFACE_EVENT_DISCONNECTED:
        if (f->kbd || f->mouse) ESP_LOGI(TAG, "%s已拔出", f->kbd ? "鍵盤" : "鼠標");
        hid_host_device_close(h);
        free_iface(f);
        break;
    default:
        return;
    }
    xTaskNotifyGive(sender);
}

// ---------------------------------------------------------------- 設備連接

static void set_protocol(hid_host_device_handle_t h, bool boot)
{
    if (hid_class_request_set_protocol(h, boot ? HID_REPORT_PROTOCOL_BOOT : HID_REPORT_PROTOCOL_REPORT) != ESP_OK && boot)
        ESP_LOGW(TAG, "不接受 Boot 協議，改照描述符讀");
}

static void setup_keyboard(hid_host_device_handle_t h, iface_t *f)
{
    size_t len = 0;
    const uint8_t *desc = hid_host_get_report_descriptor(h, &len);
    hid_iface_t io;
    const bool boot = hid_iface_boot_keyboard(&io, desc, len);
    f->io = io;
    set_protocol(h, boot);
    if (!boot) ESP_LOGI(TAG, "鍵盤照描述符讀（帶 Report ID%s）", io.mouse ? "，同一個介面也有鼠標" : "");
    // 每 100 ms（25 × 4 ms）重送一次目前狀態，不只在按鍵改變時才送：傳輸出錯被清掉的按鍵會自己恢復，
    // 不用放開重按。不支援的鍵盤會回錯誤，那就維持只在改變時送。
    if (hid_class_request_set_idle(h, 25, 0) != ESP_OK) hid_class_request_set_idle(h, 0, 0);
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

static iface_t *open_iface(hid_host_device_handle_t h, const hid_host_dev_params_t *p, bool boot)
{
    iface_t *f = NULL;
    portENTER_CRITICAL(&lock);
    for (int i = 0; i < MAX_IFACES && !f; i++) if (!ifaces[i].handle) f = &ifaces[i];
    if (f) *f = (iface_t){.handle = h, .addr = p->addr, .boot = boot};
    portEXIT_CRITICAL(&lock);
    if (!f) { ESP_LOGW(TAG, "介面太多，略過"); return NULL; }

    const hid_host_device_config_t cfg = {.callback = interface_cb, .callback_arg = f};
    esp_err_t err = hid_host_device_open(h, &cfg);
    if (err == ESP_OK) return f;
    ESP_LOGE(TAG, "設備 %u 介面 %u 打不開：%s（可能 USB 通道不足，請拔掉多餘設備）", p->addr, p->iface_num, esp_err_to_name(err));
    free_iface(f);
    return NULL;
}

static void start_iface(iface_t *f, const hid_host_dev_params_t *p, bool kbd, bool mouse)
{
    hid_host_device_handle_t h = f->handle;
    if (!h) return;                                        // 設定到一半被拔掉了
    f->kbd = kbd;
    f->mouse = mouse;
    esp_err_t err = hid_host_device_start(h);
    ESP_LOGI(TAG, "設備 %u 介面 %u：%s %s%s", p->addr, p->iface_num, kbd && mouse ? "鍵盤＋鼠標" : kbd ? "鍵盤" : "鼠標",
             err == ESP_OK ? "就緒" : esp_err_to_name(err), f->boot ? "" : "（非 Boot）");
    if (err == ESP_OK || !f->handle) return;
    hid_host_device_close(h);                              // 收不到報告就不算接上，交給 watch_usb 重試
    free_iface(f);
}

// 沒有標準介面的設備，等它的介面都報到後再看報告描述符
typedef struct { hid_host_device_handle_t handle; uint8_t addr, iface; uint32_t at; } later_t;
static later_t later[8];
static uint32_t last_connect;                              // 最後一次有介面報到
#define LATER_MS  600
#define SETTLE_MS 2000      // 同一個設備已有 Boot 介面時，等 USB 安靜這麼久，讓同時插著的真鍵鼠先接上

static void on_connected(hid_host_device_handle_t h)
{
    hid_host_dev_params_t p;
    if (hid_host_device_get_params(h, &p) != ESP_OK) return;
    last_connect = now_ms();

    // 電競鍵鼠常帶多個額外介面（燈光、驅動、媒體鍵），每開一個就佔一個 USB 通道，所以先只開標準的鍵盤、鼠標介面
    if (p.sub_class != HID_SUBCLASS_BOOT_INTERFACE ||
        (p.proto != HID_PROTOCOL_KEYBOARD && p.proto != HID_PROTOCOL_MOUSE)) {
        ESP_LOGI(TAG, "設備 %u 介面 %u：非鍵鼠主介面，略過", p.addr, p.iface_num);
        for (int i = 0; i < 8; i++) if (!later[i].handle) {
            later[i] = (later_t){h, p.addr, p.iface_num, now_ms()};
            break;
        }
        return;
    }

    iface_t *f = open_iface(h, &p, true);
    if (!f) return;
    if (p.proto == HID_PROTOCOL_KEYBOARD) setup_keyboard(h, f);
    else setup_mouse(h, f);
    start_iface(f, &p, f->io.kbd, f->io.mouse);
}

// 非 Boot 介面（有些電競鼠標、鍵盤，和無線接收器的鼠標介面）：還缺鍵盤或鼠標時，看報告描述符是不是。
// 以前整個設備有 Boot 介面就跳過，鍵鼠套裝接收器（Boot 鍵盤＋非 Boot 鼠標）的鼠標因此用不了。
// 改成看所有設備合計：已經有的那一種不再開，電競鍵鼠的額外介面照樣不佔 USB 通道
static void try_later(uint32_t now)
{
    for (int i = 0; i < 8; i++) {
        later_t l = later[i];
        if (!l.handle || now - l.at < LATER_MS) continue;
        bool kbd = false, mouse = false, sibling = false;  // 目前已經能用的（所有設備）；同一個設備有沒有 Boot 介面
        portENTER_CRITICAL(&lock);
        for (int k = 0; k < MAX_IFACES; k++) {
            const iface_t *f = &ifaces[k];
            if (f->handle) { kbd |= f->kbd; mouse |= f->mouse; sibling |= f->boot && f->addr == l.addr; }
        }
        portEXIT_CRITICAL(&lock);
        if (sibling && !(kbd && mouse) && now - last_connect < SETTLE_MS) continue;
        later[i].handle = NULL;
        if (kbd && mouse) continue;
        hid_host_dev_params_t p;
        if (hid_host_device_get_params(l.handle, &p) != ESP_OK || p.addr != l.addr || p.iface_num != l.iface) continue;   // 已拔出
        iface_t *f = open_iface(l.handle, &p, false);      // 驅動規定要先打開才能讀描述符
        if (!f) continue;
        size_t len = 0;
        const uint8_t *desc = hid_host_get_report_descriptor(l.handle, &len);
        hid_iface_t io;
        if (hid_iface_other(&io, desc, len, kbd, mouse)) {
            f->io = io;
            start_iface(f, &p, io.kbd, io.mouse);
        }
        else if (f->handle) { hid_host_device_close(l.handle); free_iface(f); }     // 不是鍵鼠，把通道還回去
    }
}

static void device_cb(hid_host_device_handle_t h, const hid_host_driver_event_t event, void *arg)
{
    const event_t ev = {EV_CONNECTED, h};
    if (event == HID_HOST_DRIVER_EVENT_CONNECTED) xQueueSend(events, &ev, 0);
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

static void look(usb_seen_t *s)
{
    static uint32_t last_reports, active;
    *s = (usb_seen_t){.conn = USB_DWC.hprt_reg.prtconnsts, .over = !gpio_get_level(KB_FLG)};
    bool busy = false;
    portENTER_CRITICAL(&lock);
    for (int i = 0; i < MAX_IFACES; i++) {
        const iface_t *f = &ifaces[i];
        if (!f->handle) continue;
        s->channels++;
        s->kbd |= f->kbd;
        s->mouse |= f->mouse;
        busy |= f->mods || f->buttons;
        for (int k = 0; k < 6; k++) busy |= f->keys[k];
    }
    busy |= mouse_reports != last_reports;
    last_reports = mouse_reports;
    portEXIT_CRITICAL(&lock);
    if (busy) active = now_ms();
    s->idle = now_ms() - active > 2000;

    usb_host_lib_info_t info;
    uint8_t addr[16];
    int n = 0;
    if (usb_host_lib_info(&info) != ESP_OK || usb_host_device_addr_list_fill(sizeof addr, addr, &n) != ESP_OK) return;
    s->devices = info.num_devices;
    s->ready = n;
    s->channels += info.num_devices;
    if (s->kbd && s->mouse) return;                         // 都正常就不用再細看
    for (int i = 0; i < n; i++) {
        usb_device_handle_t d;
        const usb_device_desc_t *desc;
        if (usb_host_device_open(client, addr[i], &d) != ESP_OK) continue;
        if (usb_host_get_device_descriptor(d, &desc) == ESP_OK && desc->bDeviceClass == USB_CLASS_HUB) { s->hubs++; s->channels++; }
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
    memset(later, 0, sizeof later);
    if (device_count()) {
        ESP_LOGW(TAG, "沒認到鍵鼠，重新連接 USB 口");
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
    uint8_t d;
    bool again = usb_watch(&w, &s, last, &d);
    if (d != usb_diag) {
        ESP_LOGI(TAG, "USB 狀態：%s（設備 %u、完成 %u、Hub %u、通道 %u/8）", WHY[d], s.devices, s.ready, s.hubs, s.channels);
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
        s->flags |= (f->kbd ? KMLINK_F_KEYBOARD : 0) | (f->mouse ? KMLINK_F_MOUSE : 0);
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

    events = xQueueCreate(16, sizeof(event_t));
    assert(events);
    // USB 在核心 0，發送在核心 1，互不搶佔
    xTaskCreatePinnedToCore(sender_task, "sender", 3072, NULL, 10, &sender, 1);
    xTaskCreatePinnedToCore(log_task, "log", 3072, NULL, 1, NULL, 1);
    xTaskCreatePinnedToCore(usb_lib_task, "usb_lib", 4096, xTaskGetCurrentTaskHandle(), 9, NULL, 0);
    ulTaskNotifyTake(pdTRUE, portMAX_DELAY);

    const hid_host_driver_config_t hid = {
        .create_background_task = true,
        .task_priority = 10,
        .stack_size = 4096,
        .core_id = 0,
        .callback = device_cb,
    };
    ESP_ERROR_CHECK(hid_host_install(&hid));
    ESP_LOGI(TAG, "等待鍵鼠接入");

    const usb_host_client_config_t cc = {.max_num_event_msg = 10, .async = {.client_event_callback = client_cb}};
    ESP_ERROR_CHECK(usb_host_client_register(&cc, &client));
    if (esp_reset_reason() != ESP_RST_SW || (restarts & ~0xFFu) != RESTART_MARK) restarts = RESTART_MARK;

    event_t ev;
    while (true) {
        bool got = xQueueReceive(events, &ev, pdMS_TO_TICKS(50));
        if (!got) {
            try_later(now_ms());
            watch_usb();
        } else if (ev.type == EV_CONNECTED) {
            on_connected(ev.handle);
        } else {
            vTaskDelay(pdMS_TO_TICKS(10));
            hid_host_dev_params_t p;
            if (hid_host_device_get_params(ev.handle, &p) != ESP_OK) continue;   // 已拔出
            ESP_LOGW(TAG, "設備 %u 傳輸錯誤，重新啟動", p.addr);
            if (hid_host_device_stop(ev.handle) != ESP_OK || hid_host_device_start(ev.handle) == ESP_OK) continue;
            for (int i = 0; i < MAX_IFACES; i++) if (ifaces[i].handle == ev.handle) {     // 起不來了：當成沒接上，讓 watch_usb 重試
                hid_host_device_close(ev.handle);
                free_iface(&ifaces[i]);
            }
        }
    }
}
