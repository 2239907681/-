// 電腦端測試：./tests/run.sh
#include <assert.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include "../common/kmlink/kmlink.h"
#include "../input-side/main/hid_iface.h"
#include "../input-side/main/kbd_parser.h"
#include "../input-side/main/mouse_parser.h"
#include "../input-side/main/usb_watch.h"

static size_t unhex(const char *h, uint8_t *o)
{
    size_t n = strlen(h) / 2;
    for (size_t i = 0; i < n; i++) { unsigned v; sscanf(h + 2 * i, "%2x", &v); o[i] = v; }
    return n;
}

static void test_mouse(void)
{
    uint8_t d[512]; mouse_layout_t m; mouse_report_t r;
    // MCHOSE A5 V2 Ultra 的真實描述符
    size_t n = unhex("05010902a10185010901a1000509190129051500250195057501810295017503810105010930093116018026ff7f75109502810609381581257f750895018106050c0a38021581257f750895018106c0c0", d);
    assert(mouse_parse_descriptor(d, n, &m));
    assert(m.report_id == 1 && m.buttons.bit == 0 && m.buttons.size == 5);
    assert(m.x.bit == 8 && m.x.size == 16 && m.y.bit == 24 && m.y.size == 16);
    assert(m.wheel.bit == 40 && m.wheel.size == 8);
    uint8_t rep[] = {1, 0x11, 0x2C, 0x01, 0x0C, 0xFE, 0xFF, 0x00};   // 左鍵+前進, +300, -500, 滾輪 -1
    assert(mouse_decode(&m, rep, sizeof rep, &r));
    assert(r.buttons == 0x11 && r.dx == 300 && r.dy == -500 && r.wheel == -1);
    rep[0] = 2; assert(!mouse_decode(&m, rep, sizeof rep, &r));
    rep[0] = 1; assert(!mouse_decode(&m, rep, 3, &r));

    // 標準 Boot 鼠標（3 鍵、8 位、無 ID）
    n = unhex("05010902a1010901a100050919012903150025019503750181029501750581010501093009311581257f750895028106c0c0", d);
    assert(mouse_parse_descriptor(d, n, &m) && m.report_id == 0 && m.buttons.size == 3 && m.x.size == 8 && !m.wheel.size);
    uint8_t b[] = {1, 0xFF, 5};
    assert(mouse_decode(&m, b, 3, &r) && r.dx == -1 && r.dy == 5 && r.wheel == 0);

    // 12 位 X/Y
    n = unhex("05010902a1010901a100050919012908150025019508750181020501093009311601f826ff07750c95028106c0c0", d);
    assert(mouse_parse_descriptor(d, n, &m) && m.x.bit == 8 && m.x.size == 12 && m.y.bit == 20);
    uint8_t t[] = {0, 0xFE, 0x3F, 0x00};                             // x = -2, y = 3
    assert(mouse_decode(&m, t, 4, &r) && r.dx == -2 && r.dy == 3);
    // 2.4G 組合接收器：鼠標在 Report ID 6，前面還有其他集合
    n = unhex("050c0901a101850319002a3c031500263c03950175108100c005010980a101850205011981298315002501950375018102950175058101c005010906a101850105071500250119002977957875018102c005010902a10185060901a1000509190129031500250195057501810295017503810105010930093109381581257f750895038106c0c006ffff0901a10185050901150026ff00750895038102c0", d);
    assert(mouse_parse_descriptor(d, n, &m) && m.report_id == 6 && m.x.bit == 8 && m.y.bit == 16 && m.wheel.bit == 24);

    // 鍵盤描述符不能誤判成鼠標
    n = unhex("05010906a101050719e029e71500250195087501810295017508810395067508150026ff00050719002aff0081002501950575010508190129059102950175039103c0", d);
    assert(!mouse_parse_descriptor(d, n, &m));
    // 任意截斷和隨機資料都不能越界（配合 ASan）
    srand(1);
    for (int i = 0; i < 200000; i++) {
        size_t l = rand() % 64; uint8_t *p = malloc(l ? l : 1);
        for (size_t k = 0; k < l; k++) p[k] = rand();
        if (mouse_parse_descriptor(p, l, &m)) mouse_decode(&m, p, l, &r);
        free(p);
    }
}

static bool same(const kmlink_state_t *a, const kmlink_state_t *b)
{
    return a->session == b->session && a->seq == b->seq && a->mods == b->mods && !memcmp(a->keys, b->keys, 6) &&
           a->buttons == b->buttons && a->x == b->x && a->y == b->y && a->wheel == b->wheel && a->flags == b->flags && a->diag == b->diag;
}

static void test_link(void)
{
    kmlink_rx_t rx = {0}; kmlink_state_t prev, s = {7, 1, 2, {4, 0xA5, 0x5A, 0xA5}, 3, 0xA55A, 65535, 9, 3, 5}, r;
    uint8_t f[KMLINK_FRAME_LEN]; int ok = 0;
    kmlink_encode(&s, f);
    for (int i = 0; i < KMLINK_FRAME_LEN; i++) if (kmlink_feed(&rx, f[i], &r)) ok++;
    assert(ok == 1 && same(&s, &r));

    // 隨機雜訊、掉 byte、壞 byte：不能解出錯誤的幀，線路恢復後必須重新同步
    srand(2); int good = 0, late = 0, bad_frames = 0, clean = 0;
    for (int i = 0; i < 100000; i++) {
        prev = s; s.seq = i; s.x = rand(); s.y = rand(); s.keys[2] = rand(); kmlink_encode(&s, f);
        int mode = rand() % 10, at = rand() % KMLINK_FRAME_LEN;
        if (mode > 1) clean++;
        if (mode == 1) f[at] ^= 1 << (rand() % 8);
        for (int k = 0; k < KMLINK_FRAME_LEN; k++) {
            if (mode == 0 && k == at) continue;
            if (kmlink_feed(&rx, f[k], &r)) { if (same(&s, &r)) good++; else if (same(&prev, &r)) late++; else bad_frames++; }
        }
    }
    printf("link: 乾淨幀 %d，收到 %d，遲到但內容正確 %d，錯誤幀 %d\n", clean, good, late, bad_frames);
    assert(bad_frames == 0 && good > clean * 85 / 100);
}

static void test_kbd(void)
{
    uint8_t d[512], mods = 0, k[6] = {0}; kbd_layout_t m;
    // 標準 6 鍵鍵盤
    size_t n = unhex("05010906a101050719e029e71500250195087501810295017508810395067508150026ff00050719002aff0081002501950575010508190129059102950175039103c0", d);
    assert(kbd_parse_descriptor(d, n, &m) && !m.has_id);
    const uint8_t a[] = {0x02, 0, 0x1A, 0x04, 0, 0, 0, 0};                       // Shift + W + A
    assert(kbd_decode(&m, a, 8, &mods, k) && mods == 2 && k[0] == 0x1A && k[1] == 4 && !k[2]);
    const uint8_t over[] = {0x02, 0, 1, 1, 1, 1, 1, 1};                          // 按太多鍵：保留上一次
    assert(kbd_decode(&m, over, 8, &mods, k) && k[0] == 0x1A);
    const uint8_t up[8] = {0};
    assert(kbd_decode(&m, up, 8, &mods, k) && !mods && !k[0]);

    // 2.4G 組合接收器：鍵盤在 Report ID 5，修飾鍵 8 位元＋120 鍵位元圖；同一份描述符裡也有鼠標
    n = unhex("050c0901a101850319002a3c031500263c03950175108100c005010980a101850205011981298315002501950375018102950175058101c005010906a101850105071500250119002977957875018102c005010902a10185060901a1000509190129031500250195057501810295017503810105010930093109381581257f750895038106c0c006ffff0901a10185050901150026ff00750895038102c0", d);
    mouse_layout_t mm;
    assert(kbd_parse_descriptor(d, n, &m) && m.has_id && m.n == 1 && m.f[0].id == 1 && mouse_parse_descriptor(d, n, &mm));
    uint8_t r[16] = {1}; r[1 + 0x1A / 8] = 1 << (0x1A % 8); r[1 + 0x2C / 8] |= 1 << (0x2C % 8);       // W、空格
    mods = 2;                                                                                       // 這份報告沒有修飾鍵：不能動
    assert(kbd_decode(&m, r, sizeof r, &mods, k) && k[0] == 0x1A && k[1] == 0x2C && !k[2] && mods == 2);
    r[0] = 6; assert(!kbd_decode(&m, r, sizeof r, &mods, k) && k[0] == 0x1A);                        // 鼠標的報告

    // 修飾鍵和全鍵無衝位元圖在同一份、帶 Report ID
    n = unhex("05010906a1018501050719e029e71500250175019508810205071900296f95708102c0", d);
    assert(kbd_parse_descriptor(d, n, &m) && m.n == 2);
    uint8_t q[16] = {1, 0x01}; for (int u = 4; u < 12; u++) q[2 + u / 8] |= 1 << (u % 8);             // Ctrl + 8 個字母：只留 6 個
    assert(kbd_decode(&m, q, 16, &mods, k) && mods == 1 && k[0] == 4 && k[5] == 9);

    // 鼠標、媒體鍵、電源鍵不能當成鍵盤
    n = unhex("05010902a1010901a100050919012903150025019503750181029501750581010501093009311581257f750895028106c0c0", d);
    assert(!kbd_parse_descriptor(d, n, &m));
    n = unhex("05010980a101850205011981298315002501950375018102950175058101c0", d);
    assert(!kbd_parse_descriptor(d, n, &m));
    srand(3);
    for (int i = 0; i < 200000; i++) {                                           // 真的描述符隨機改壞，配合 ASan
        uint8_t src[256]; size_t l = unhex("05010906a1018501050719e029e71500250175019508810205071900296f95708102c0", src);
        for (int e = rand() % 6; e > 0; e--) src[rand() % l] = rand();
        l = 1 + rand() % l;
        uint8_t *p = malloc(l); memcpy(p, src, l);
        if (kbd_parse_descriptor(p, l, &m)) kbd_decode(&m, p, rand() % (l + 1), &mods, k);
        free(p);
    }
}

// 無線接收器（2026-12-15 很多用戶反饋無線鍵鼠用不了）：每個介面怎麼讀
static void test_iface(void)
{
    uint8_t d[512]; hid_iface_t f; hid_state_t s;
    // 1. 鍵鼠套裝：介面 0 標準 Boot 鍵盤，介面 1 非 Boot（鼠標 ID 1，16 位位移＋媒體鍵 ID 3＋電源鍵 ID 4）
    size_t n = unhex("05010906a101050719e029e71500250195087501810295017508810395067508150026ff00050719002aff0081002501950575010508190129059102950175039103c0", d);
    assert(hid_iface_boot_keyboard(&f, d, n) && f.kbd && f.fixed && !f.mouse);              // 一般鍵盤照舊切 Boot
    s = (hid_state_t){0};
    const uint8_t key[8] = {0x02, 0, 0x1A, 0, 0, 0, 0, 0};
    assert(!hid_iface_input(&f, key, 8, &s) && s.mods == 2 && s.keys[0] == 0x1A);
    const char *recv = "05010902a10185010901a1000509190129051500250195057501810295017503810105010930093116018026ff7f75109502810609381581257f750895018106c0c0"
                       "050c0901a1018503150026ff0219002aff02751095018100c0"
                       "05010980a10185041500250175019503098109820983810295058101c0";
    n = unhex(recv, d);
    assert(!hid_iface_other(&f, d, n, true, true));                                          // 鍵鼠都有了：不佔通道
    assert(hid_iface_other(&f, d, n, true, false) && f.mouse && !f.kbd);                      // 舊版整個設備有 Boot 就跳過
    assert(!hid_iface_other(&f, d, n, false, true));                                         // 媒體鍵、電源鍵不算鍵盤
    hid_iface_other(&f, d, n, true, false);
    s = (hid_state_t){0};
    const uint8_t mv[] = {1, 0x01, 0xFE, 0xFF, 0x03, 0x00, 0xFF};
    assert(hid_iface_input(&f, mv, sizeof mv, &s) && s.buttons == 1 && s.dx == -2 && s.dy == 3 && s.wheel == -1);
    const uint8_t vol[] = {3, 0xE9, 0x00};
    assert(!hid_iface_input(&f, vol, sizeof vol, &s) && s.dx == -2 && s.buttons == 1);       // 媒體鍵不影響鼠標

    // 2. 鍵盤和鼠標在同一個 Boot 鍵盤介面（鍵盤 ID 1、鼠標 ID 6）：不能切 Boot，兩種都要
    n = unhex("050c0901a101850319002a3c031500263c03950175108100c005010980a101850205011981298315002501950375018102950175058101c005010906a101850105071500250119002977957875018102c005010902a10185060901a1000509190129031500250195057501810295017503810105010930093109381581257f750895038106c0c006ffff0901a10185050901150026ff00750895038102c0", d);
    assert(!hid_iface_boot_keyboard(&f, d, n) && f.kbd && f.mouse && !f.fixed);
    s = (hid_state_t){0};
    uint8_t r[16] = {1}; r[1 + 0x1A / 8] = 1 << (0x1A % 8);
    assert(!hid_iface_input(&f, r, sizeof r, &s) && s.keys[0] == 0x1A);
    const uint8_t m6[] = {6, 0x01, 0xFE, 0x03, 0x01};
    assert(hid_iface_input(&f, m6, sizeof m6, &s) && s.dx == -2 && s.dy == 3 && s.wheel == 1 && s.keys[0] == 0x1A);

    // 3. Boot 鍵盤帶 Report ID：不理會切 Boot 的接收器會送 9 byte，舊版把 ID 當成修飾鍵（像一直按著 Ctrl）
    n = unhex("05010906a1018501050719e029e715002501750195088102950175088103950675081500" "26ff0019002aff008100c0", d);
    assert(!hid_iface_boot_keyboard(&f, d, n) && f.kbd && !f.mouse && !f.fixed);
    s = (hid_state_t){0};
    const uint8_t k9[] = {1, 0x02, 0, 0x04, 0, 0, 0, 0, 0};
    hid_iface_input(&f, k9, sizeof k9, &s);
    assert(s.mods == 2 && s.keys[0] == 4 && !s.keys[1]);

    // 4. 沒有 Report ID 的全鍵無衝鍵盤宣稱 Boot、卻不理會切換：收到的不是 8 byte 就照描述符讀
    n = unhex("05010906a101050719e029e7150025017501950881021900297795788102c0", d);
    assert(hid_iface_boot_keyboard(&f, d, n) && f.fixed && f.parsed);
    s = (hid_state_t){0};
    uint8_t q[16] = {0x01}; q[1 + 0x16 / 8] |= 1 << (0x16 % 8);                               // Ctrl + S
    hid_iface_input(&f, q, sizeof q, &s);
    assert(s.mods == 1 && s.keys[0] == 0x16);
    const uint8_t b8[8] = {0x04, 0, 0x07, 0, 0, 0, 0, 0};                                     // 有切成 Boot 時照 8 byte
    hid_iface_input(&f, b8, 8, &s);
    assert(s.mods == 4 && s.keys[0] == 7);
    const uint8_t roll[8] = {0, 0, 1, 1, 1, 1, 1, 1};                                         // 按太多鍵：保留上一次
    hid_iface_input(&f, roll, 8, &s);
    assert(s.keys[0] == 7);

    // 5. 看不懂的鼠標描述符：Boot 格式
    n = unhex("06ffff0901a10185050901150026ff00750895038102c0", d);
    assert(hid_iface_boot_mouse(&f, d, n) && f.mouse && f.layout.x.size == 8);
    s = (hid_state_t){0};
    const uint8_t bm[3] = {0x02, 0x05, 0xFB};
    assert(hid_iface_input(&f, bm, 3, &s) && s.buttons == 2 && s.dx == 5 && s.dy == -5);
    assert(hid_iface_boot_mouse(&f, NULL, 0) && f.layout.x.size == 8);                       // 沒有描述符也用 Boot

    srand(5);                                                                                 // 隨機改壞描述符和報告，配合 ASan
    for (int i = 0; i < 100000; i++) {
        uint8_t src[256]; size_t l = unhex(recv, src);
        for (int e = rand() % 6; e > 0; e--) src[rand() % l] = rand();
        l = 1 + rand() % l;
        uint8_t *p = malloc(l); memcpy(p, src, l);
        switch (i % 3) {
        case 0: hid_iface_boot_keyboard(&f, p, l); break;
        case 1: hid_iface_boot_mouse(&f, p, l); break;
        default: hid_iface_other(&f, p, l, rand() & 1, rand() & 1); break;
        }
        hid_iface_input(&f, p, rand() % (l + 1), &s);
        free(p);
    }
}

// 每 250 ms 看一次，回傳第一次要求重新連接的時間（-1 = 沒有）
static int run(usb_watch_t *w, usb_seen_t s, uint32_t *t, int ms, uint8_t *d)
{
    for (int i = 0; i < ms; i += 250) { *t += 250; if (usb_watch(w, &s, *t, d)) return i + 250; }
    return -1;
}

static void test_watch(void)
{
    usb_watch_t w = {0}; uint32_t t = 0; uint8_t d;
    const usb_seen_t none = {.idle = true}, stuck = {.conn = true, .idle = true, .devices = 1, .channels = 1},
        hub = {.conn = true, .idle = true, .devices = 1, .ready = 1, .hubs = 1, .channels = 2},
        both = {.conn = true, .kbd = true, .mouse = true, .devices = 3, .ready = 3, .channels = 6};
    // 沒插東西：說沒有設備，不重試
    assert(run(&w, none, &t, 1000, &d) < 0 && d == KMLINK_D_TRYING);
    assert(run(&w, none, &t, 60000, &d) < 0 && d == KMLINK_D_NONE);
    // 識別失敗：4 秒後重試，之後一直試，間隔變長
    assert(run(&w, stuck, &t, 9000, &d) <= 4250 && d == KMLINK_D_TRYING);
    int n = 1; uint32_t t0 = t;
    while (t - t0 < 300000) if (run(&w, stuck, &t, 1000, &d) > 0) n++;
    assert(d == KMLINK_D_FAILED && n >= 10 && n <= 20);
    // 重新連接時短暫沒有東西，不能說成「沒插」
    assert(run(&w, none, &t, 1000, &d) < 0 && d == KMLINK_D_TRYING);
    // 認到了就停
    assert(run(&w, both, &t, 60000, &d) < 0 && d == KMLINK_D_OK);
    // Hub 一個個認：每次多一個設備就重新計時，不能打斷
    w = (usb_watch_t){0}; t = 0;
    for (int i = 1; i <= 6; i++) { usb_seen_t s = hub; s.devices = s.ready = i; assert(run(&w, s, &t, 3500, &d) < 0); }
    // 只有 Hub、不是鍵鼠、通道用完、過流
    w = (usb_watch_t){0}; t = 0; run(&w, hub, &t, 9000, &d); usb_watch(&w, &hub, t += 250, &d); assert(d == KMLINK_D_HUB_ONLY);
    usb_seen_t s = hub; s.hubs = 0; usb_watch(&w, &s, t += 250, &d); assert(d == KMLINK_D_NOT_HID);
    s.channels = 8; usb_watch(&w, &s, t += 250, &d); assert(d == KMLINK_D_FULL);
    s.over = true; assert(run(&w, s, &t, 60000, &d) < 0 && d == KMLINK_D_OVERCURRENT);
    // 只接鍵盤（正常用法）：永遠不重試
    w = (usb_watch_t){0}; t = 0;
    s = (usb_seen_t){.conn = true, .kbd = true, .idle = true, .devices = 1, .ready = 1, .channels = 2};
    assert(run(&w, s, &t, 600000, &d) < 0 && d == KMLINK_D_OK);
    // 鍵盤能用、鼠標識別失敗：閒著才重試，最多兩次；正在用就不打斷
    s.devices = 3; s.hubs = 1; s.ready = 2;
    s.idle = false; assert(run(&w, s, &t, 600000, &d) < 0 && d == KMLINK_D_FAILED);
    s.idle = true; n = 0; t0 = t;
    while (t - t0 < 600000) if (run(&w, s, &t, 1000, &d) > 0) n++;
    assert(n == 2);
    s.channels = 8; assert(run(&w, s, &t, 60000, &d) < 0 && d == KMLINK_D_FULL);
    // 時間回繞
    w = (usb_watch_t){0}; t = UINT32_MAX - 1000; usb_watch(&w, &stuck, t, &d);
    assert(run(&w, stuck, &t, 9000, &d) == 4000);
}

int main(void) { test_mouse(); test_kbd(); test_iface(); test_link(); test_watch(); puts("全部通過"); }
