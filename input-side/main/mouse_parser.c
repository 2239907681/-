#include "mouse_parser.h"
#include <string.h>

#define MAX_USAGES  16
#define MAX_REPORTS 8

typedef struct { uint32_t page, report_size, report_count; uint8_t report_id; } globals_t;

static bool complete(const mouse_layout_t *m) { return m->x.size && m->y.size; }

bool mouse_parse_descriptor(const uint8_t *d, size_t len, mouse_layout_t *out)
{
    globals_t g = {0}, stack[4];
    int sp = 0, depth = 0, mouse_depth = 0;
    uint32_t usages[MAX_USAGES], umin = 0, umax = 0;
    int nu = 0;
    bool has_range = false;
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
            if (nu < MAX_USAGES) usages[nu++] = n == 4 ? v : (g.page << 16 | v);
            break;
        case 0x18: umin = n == 4 ? v : (g.page << 16 | v); has_range = true; break;
        case 0x28: umax = n == 4 ? v : (g.page << 16 | v); has_range = true; break;

        case 0xA0:                                    // Collection
            depth++;
            if (v == 1 && nu > 0 && usages[0] == 0x00010002 && !mouse_depth) mouse_depth = depth;
            nu = 0; has_range = false; umin = umax = 0;
            break;
        case 0xC0:                                    // End Collection
            if (mouse_depth && depth == mouse_depth) {
                if (complete(&cur)) { *out = cur; return true; }
                memset(&cur, 0, sizeof cur);
                mouse_depth = 0;
            }
            depth--;
            nu = 0; has_range = false; umin = umax = 0;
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

            if (mouse_depth && !constant && variable && g.report_size <= 32) {
                // 已有 X/Y 後，其他 Report ID 的欄位不屬於同一份報告
                if (!complete(&cur) && cur.report_id != g.report_id) {
                    memset(&cur, 0, sizeof cur);
                    cur.report_id = g.report_id;
                }
                if (cur.report_id == g.report_id) {
                    for (uint32_t k = 0; k < g.report_count && k < 64; k++) {
                        uint32_t u = 0;
                        if (has_range) u = umin + k <= umax ? umin + k : umax;
                        else if (nu) u = usages[(int)k < nu ? (int)k : nu - 1];
                        uint32_t bit = base + k * g.report_size;
                        hid_field_t f = {(uint16_t)bit, (uint8_t)g.report_size};
                        if (u == 0x00090001 && g.report_size == 1 && !cur.buttons.size) {
                            uint32_t c = g.report_count - k;
                            cur.buttons = (hid_field_t){(uint16_t)bit, (uint8_t)(c > 8 ? 8 : c)};
                        } else if (relative && u == 0x00010030 && !cur.x.size) cur.x = f;
                        else if (relative && u == 0x00010031 && !cur.y.size) cur.y = f;
                        else if (relative && u == 0x00010038 && !cur.wheel.size) cur.wheel = f;
                    }
                }
            }
            pos[p].bits += g.report_size * g.report_count;
            nu = 0; has_range = false; umin = umax = 0;
            break;
        }
        case 0x90: case 0xB0:                         // Output / Feature
            nu = 0; has_range = false; umin = umax = 0;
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
