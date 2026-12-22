#include "kbd_parser.h"
#include <string.h>

#define MAX_REPORTS 24
#define MAX_USAGES  64
#define MODS        0xE0        // 左 Ctrl，到 0xE7 右 GUI

typedef struct { uint32_t page, size, count; int32_t lmin; uint8_t id; } globals_t;

static void add(kbd_layout_t *m, kbd_field_t f) { if (m->n < KBD_FIELDS) m->f[m->n++] = f; }
static uint32_t full_usage(uint32_t u, bool ext, uint32_t page) { return ext ? u : ((page << 16) | (u & 0xFFFF)); }

bool kbd_parse_descriptor(const uint8_t *d, size_t len, kbd_layout_t *out)
{
    globals_t g = {0}, stack[4];
    int sp = 0, depth = 0, nu = 0, npos = 0;
    uint32_t usages[MAX_USAGES], umin = 0, umax = 0;
    bool uext[MAX_USAGES] = {0}, min_ext = false, max_ext = false, has_min = false, has_max = false;
    struct { uint8_t id; uint32_t bits; } pos[MAX_REPORTS];
    *out = (kbd_layout_t){0};

    for (size_t i = 0; i < len;) {
        const uint8_t h = d[i++];
        if (h == 0xFE) { if (i + 1 >= len) break; i += 2 + (size_t)d[i]; continue; }     // long item
        int n = h & 3; if (n == 3) n = 4;
        if (i + n > len) break;
        uint32_t v = 0;
        for (int k = 0; k < n; k++) v |= (uint32_t)d[i + k] << (8 * k);
        i += n;
        bool main_item = false;
        switch (h & 0xFC) {
        case 0x04: g.page = v; break;
        case 0x14: g.lmin = n == 1 ? (int8_t)v : n == 2 ? (int16_t)v : (int32_t)v; break;
        case 0x74: g.size = v; break;
        case 0x94: g.count = v; break;
        case 0x84: g.id = v; out->has_id = true; break;
        case 0xA4: if (sp < 4) stack[sp++] = g; break;
        case 0xB4: if (sp > 0) g = stack[--sp]; break;
        case 0x08: if (nu < MAX_USAGES) { usages[nu] = v; uext[nu++] = n == 4; } break;
        case 0x18: umin = v; min_ext = n == 4; has_min = true; break;
        case 0x28: umax = v; max_ext = n == 4; has_max = true; break;
        case 0xA0:
            depth++;
            main_item = true;
            break;
        case 0xC0:
            if (depth > 0) depth--;
            main_item = true;
            break;
        case 0x80: {                                        // Input：Usage Page 在 Usage Min/Max 後才切換的描述符也能對齊
            int p = 0;
            while (p < npos && pos[p].id != g.id) p++;
            if (p == npos) {
                if (npos == MAX_REPORTS) return false;
                pos[npos].id = g.id; pos[npos++].bits = 0;
            }
            const uint32_t at = pos[p].bits;
            const bool range = has_min || has_max;
            const uint32_t lo = full_usage(has_min ? umin : umax, has_min ? min_ext : max_ext, g.page);
            const uint32_t hi = full_usage(has_max ? umax : umin, has_max ? max_ext : min_ext, g.page);
            if (depth > 0 && !(v & 1) && at < 2048) {
                kbd_field_t f = {.bit = (uint16_t)at, .id = g.id, .count = g.count > 255 ? 255 : (uint8_t)g.count};
                if (!(v & 2)) {
                    if ((g.size == 8 || g.size == 16) && (at % 8) == 0 && range && (lo >> 16) == 7) {
                        int64_t off = (int64_t)(lo & 0xFFFF) - (int64_t)g.lmin;
                        if (off >= -32768 && off <= 32767) {
                            f.array = (uint8_t)(g.size / 8);
                            f.usage = (int16_t)off;
                            add(out, f);
                        }
                    }
                } else if (g.size == 1 && range && (lo >> 16) == 7 && hi >= lo) {
                    f.usage = (int16_t)(lo & 0xFFFF);
                    uint32_t span = hi - lo + 1;
                    if (f.count > span) f.count = (uint8_t)span;
                    add(out, f);
                } else if (g.size == 1 && !range && nu > 0) {
                    for (uint32_t k = 0; k < g.count && k < 256 && at + k < 2048; k++) {
                        int idx = (int)k < nu ? (int)k : nu - 1;
                        uint32_t u = full_usage(usages[idx], uext[idx], g.page);
                        if ((u >> 16) == 7) add(out, (kbd_field_t){.bit = (uint16_t)(at + k), .id = g.id, .count = 1, .usage = (int16_t)(u & 0xFFFF)});
                    }
                }
            }
            uint64_t step = (uint64_t)g.size * g.count;
            pos[p].bits = pos[p].bits + step > 65535 ? 65535 : (uint32_t)(pos[p].bits + step);
            main_item = true;
            break;
        }
        case 0x90: case 0xB0: main_item = true; break;      // Output / Feature
        default: break;
        }
        if (main_item) { nu = 0; has_min = has_max = min_ext = max_ext = false; umin = umax = 0; }
    }
    for (int k = 0; k < out->n; k++)
        if (out->f[k].array || (out->f[k].usage <= 4 && out->f[k].usage + out->f[k].count > 0x1D)) return true;
    return false;
}

bool kbd_decode(const kbd_layout_t *m, const uint8_t *d, size_t len, uint8_t *mods, uint8_t keys[6])
{
    uint8_t id = 0, nm = 0, nk[6] = {0};
    if (m->has_id) { if (!len) return false; id = *d++; len--; }
    bool any = false, see_mods = false, see_keys = false, rollover = false;
    int n = 0;
    for (int i = 0; i < m->n; i++) {
        const kbd_field_t *f = &m->f[i];
        if (f->id != id) continue;
        any = true;
        if (f->array) {
            see_keys = true;
            const int step = f->array;
            for (int k = 0; k < f->count && (int)(f->bit / 8) + k * step + step <= (int)len; k++) {
                const uint8_t *p = d + f->bit / 8 + k * step;
                const int raw = step == 2 ? (p[0] | (p[1] << 8)) : p[0];
                const int u = raw + f->usage;
                if (u == 1) rollover = true;                                          // 按太多鍵
                else if (u >= 4 && u < MODS && n < 6) nk[n++] = (uint8_t)u;
            }
        } else for (int k = 0; k < f->count; k++) {
            const int u = f->usage + k, b = f->bit + k;
            if (b / 8 >= (int)len) break;
            const bool on = d[b / 8] >> (b % 8) & 1;
            if (u >= MODS && u <= MODS + 7) { see_mods = true; nm |= on << (u - MODS); }
            else if (u >= 4 && u < MODS) { see_keys = true; if (on && n < 6) nk[n++] = u; }
        }
    }
    if (see_mods) *mods = nm;
    if (see_keys && !rollover) memcpy(keys, nk, 6);
    return any;
}
