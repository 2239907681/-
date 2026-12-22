#include "mouse_parser.h"
#include <string.h>

#define MAX_USAGES  32
#define MAX_REPORTS 12

typedef struct { uint32_t page, report_size, report_count; uint8_t report_id; } globals_t;

static bool complete(const mouse_layout_t *m) { return m->x.size && m->y.size; }
static uint32_t full_usage(uint32_t u, bool ext, uint32_t page) { return ext ? u : ((page << 16) | (u & 0xFFFF)); }

bool mouse_parse_descriptor(const uint8_t *d, size_t len, mouse_layout_t *out)
{
    globals_t g = {0}, stack[4];
    int sp = 0, depth = 0, mouse_depth = 0;
    uint32_t usages[MAX_USAGES], umin = 0, umax = 0;
    bool uext[MAX_USAGES] = {0}, min_ext = false, max_ext = false, has_min = false, has_max = false;
    int nu = 0;
    struct { uint8_t id; uint32_t bits; } pos[MAX_REPORTS] = {0};   // 每個 Report ID 各自的位元位置
    int npos = 0;
    mouse_layout_t cur = {0};

    for (size_t i = 0; i < len;) {
        uint8_t h = d[i++];
        if (h == 0xFE) {                              // long item，略過
            if (i + 1 >= len) break;
            i += 2 + (size_t)d[i];
            continue;
        }
        int n = h & 3; if (n == 3) n = 4;
        if (i + n > len) break;
        uint32_t v = 0;
        for (int k = 0; k < n; k++) v |= (uint32_t)d[i + k] << (8 * k);
        i += n;

        switch (h & 0xFC) {
        case 0x04: g.page = v; break;
        case 0x74: g.report_size = v; break;
        case 0x94: g.report_count = v; break;
        case 0x84: g.report_id = v; break;
        case 0xA4: if (sp < 4) stack[sp++] = g; break;
        case 0xB4: if (sp > 0) g = stack[--sp]; break;

        case 0x08:
            if (nu < MAX_USAGES) { usages[nu] = v; uext[nu++] = n == 4; }
            break;
        case 0x18: umin = v; min_ext = n == 4; has_min = true; break;
        case 0x28: umax = v; max_ext = n == 4; has_max = true; break;

        case 0xA0:                                    // Collection（Mouse = 0x00010002，部分接收器／軌跡球用 Pointer = 0x00010001）
            depth++;
            if (v == 1 && !mouse_depth) {
                for (int k = 0; k < nu; k++) {
                    uint32_t cu = full_usage(usages[k], uext[k], g.page);
                    if (cu == 0x00010002 || cu == 0x00010001) { mouse_depth = depth; break; }
                }
            }
            nu = 0; has_min = has_max = min_ext = max_ext = false; umin = umax = 0;
            break;
        case 0xC0:                                    // End Collection
            if (mouse_depth && depth == mouse_depth) {
                if (complete(&cur)) { *out = cur; return true; }
                memset(&cur, 0, sizeof cur);
                mouse_depth = 0;
            }
            if (depth > 0) depth--;
            nu = 0; has_min = has_max = min_ext = max_ext = false; umin = umax = 0;
            break;

        case 0x80: {                                  // Input
            int p = 0;
            while (p < npos && pos[p].id != g.report_id) p++;
            if (p == npos) {
                if (npos == MAX_REPORTS) return false;
                pos[npos++].id = g.report_id;
            }
            uint32_t base = pos[p].bits;
            bool constant = v & 1, variable = v & 2, relative = v & 4;
            bool has_range = has_min || has_max;
            uint32_t lo = full_usage(has_min ? umin : umax, has_min ? min_ext : max_ext, g.page);
            uint32_t hi = full_usage(has_max ? umax : umin, has_max ? max_ext : min_ext, g.page);

            if (mouse_depth && !constant && variable && g.report_size <= 32 && base < 4096) {
                // 已有 X/Y 後，其他 Report ID 的欄位不屬於同一份報告
                if (!complete(&cur) && cur.report_id != g.report_id) {
                    memset(&cur, 0, sizeof cur);
                    cur.report_id = g.report_id;
                }
                if (cur.report_id == g.report_id) {
                    for (uint32_t k = 0; k < g.report_count && k < 64; k++) {
                        uint32_t u = 0;
                        if (has_range && hi >= lo) u = k <= hi - lo ? lo + k : hi;
                        else if (nu) {
                            int idx = (int)k < nu ? (int)k : nu - 1;
                            u = full_usage(usages[idx], uext[idx], g.page);
                        }
                        uint32_t bit = base + k * g.report_size;
                        hid_field_t f = {(uint16_t)bit, (uint8_t)g.report_size};
                        if (u == 0x00090001 && g.report_size == 1 && !cur.buttons.size) {
                            uint32_t c = g.report_count - k;
                            cur.buttons = (hid_field_t){(uint16_t)bit, (uint8_t)(c > 8 ? 8 : c)};
                        } else if (cur.buttons.size && cur.buttons.size < 8 && g.report_size == 1 &&
                                   u == 0x00090000u + cur.buttons.size + 1 &&
                                   bit == (uint32_t)cur.buttons.bit + cur.buttons.size) {
                            // 部分滑鼠把左中右鍵（1..3）與側鍵（4..5）拆成兩段連續 Input 宣告
                            uint32_t tot = (uint32_t)cur.buttons.size + (g.report_count - k);
                            cur.buttons.size = (uint8_t)(tot > 8 ? 8 : tot);
                        } else if (relative && u == 0x00010030 && !cur.x.size) cur.x = f;
                        else if (relative && u == 0x00010031 && !cur.y.size) cur.y = f;
                        else if (relative && u == 0x00010038 && !cur.wheel.size) cur.wheel = f;
                    }
                }
            }
            uint64_t step = (uint64_t)g.report_size * g.report_count;
            pos[p].bits = pos[p].bits + step > 65535 ? 65535 : (uint32_t)(pos[p].bits + step);
            nu = 0; has_min = has_max = min_ext = max_ext = false; umin = umax = 0;
            break;
        }
        case 0x90: case 0xB0:                         // Output / Feature
            nu = 0; has_min = has_max = min_ext = max_ext = false; umin = umax = 0;
            break;
        default: break;
        }
    }
    return false;
}

static uint32_t get_bits(const uint8_t *d, hid_field_t f)
{
    uint32_t v = 0;
    for (int i = 0; i < f.size; i++) {
        uint32_t b = f.bit + i;
        v |= (uint32_t)((d[b / 8] >> (b % 8)) & 1) << i;
    }
    return v;
}

static int32_t get_signed(const uint8_t *d, hid_field_t f)
{
    uint32_t v = get_bits(d, f);
    if (f.size && f.size < 32 && (v >> (f.size - 1) & 1)) v |= ~0u << f.size;
    return (int32_t)v;
}

static bool fits(hid_field_t f, size_t len) { return f.bit + f.size <= len * 8; }

bool mouse_decode(const mouse_layout_t *m, const uint8_t *data, size_t len, mouse_report_t *out)
{
    if (m->report_id) {
        if (len < 1 || data[0] != m->report_id) return false;
        data++; len--;
    }
    if (!fits(m->x, len) || !fits(m->y, len) || !fits(m->buttons, len)) return false;
    out->buttons = (uint8_t)get_bits(data, m->buttons);
    out->dx = get_signed(data, m->x);
    out->dy = get_signed(data, m->y);
    out->wheel = fits(m->wheel, len) ? get_signed(data, m->wheel) : 0;
    return true;
}
