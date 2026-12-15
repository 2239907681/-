#include "kbd_parser.h"
#include <string.h>

#define MAX_REPORTS 16
#define MAX_USAGES  16
#define MODS        0xE0        // 左 Ctrl，到 0xE7 右 GUI

typedef struct { uint32_t page, size, count; int32_t lmin; uint8_t id; } globals_t;

static void add(kbd_layout_t *m, kbd_field_t f) { if (m->n < KBD_FIELDS) m->f[m->n++] = f; }

bool kbd_parse_descriptor(const uint8_t *d, size_t len, kbd_layout_t *out)
{
    globals_t g = {0}, stack[4];
    int sp = 0, depth = 0, inside = 0, nu = 0, npos = 0;
    uint32_t usages[MAX_USAGES], umin = 0, umax = 0;
    bool range = false;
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
        const uint32_t full = n == 4 ? v : (g.page << 16 | v);
        bool main_item = false;
        switch (h & 0xFC) {
        case 0x04: g.page = v; break;
        case 0x14: g.lmin = n == 1 ? (int8_t)v : n == 2 ? (int16_t)v : (int32_t)v; break;
        case 0x74: g.size = v; break;
        case 0x94: g.count = v; break;
        case 0x84: g.id = v; out->has_id = true; break;
        case 0xA4: if (sp < 4) stack[sp++] = g; break;
        case 0xB4: if (sp > 0) g = stack[--sp]; break;
        case 0x08: if (nu < MAX_USAGES) usages[nu++] = full; break;
        case 0x18: umin = full; range = true; break;
        case 0x28: umax = full; range = true; break;
        case 0xA0:                                          // Collection：只看鍵盤、小鍵盤
            depth++;
            if (v == 1 && nu && (usages[0] == 0x00010006 || usages[0] == 0x00010007) && !inside) inside = depth;
            main_item = true;
            break;
        case 0xC0:
            if (inside == depth) inside = 0;
            depth--;
            main_item = true;
            break;
        case 0x80: {                                        // Input
            int p = 0;
            while (p < npos && pos[p].id != g.id) p++;
            if (p == npos) {
                if (npos == MAX_REPORTS) return false;
                pos[npos].id = g.id; pos[npos++].bits = 0;
            }
            const uint32_t at = pos[p].bits;
            if (inside && !(v & 1) && at < 2048) {
                kbd_field_t f = {.bit = at, .id = g.id, .count = g.count > 255 ? 255 : g.count};
                if (!(v & 2)) {
                    if (g.size == 8 && range && umin >> 16 == 7) { f.array = true; f.usage = (int)(umin & 0xFFFF) - g.lmin; add(out, f); }
                } else if (g.size == 1 && range && umin >> 16 == 7) {
                    f.usage = umin & 0xFFFF;
                    if (f.count > umax - umin + 1) f.count = umax - umin + 1;
                    add(out, f);
                } else if (g.size == 1 && !range) {
                    for (uint32_t k = 0; k < g.count && (int)k < nu; k++)
                        if (usages[k] >> 16 == 7) add(out, (kbd_field_t){.bit = at + k, .id = g.id, .count = 1, .usage = usages[k] & 0xFFFF});
                }
            }
            pos[p].bits += g.size * g.count;
            main_item = true;
            break;
        }
        case 0x90: case 0xB0: main_item = true; break;      // Output / Feature
        default: break;
        }
        if (main_item) { nu = 0; range = false; umin = umax = 0; }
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
            for (int k = 0; k < f->count && f->bit / 8 + k < (int)len; k++) {       // 8 位元的陣列都在整數 byte 上
                const int u = d[f->bit / 8 + k] + f->usage;
                if (u == 1) rollover = true;                                          // 按太多鍵
                else if (u >= 4 && u < MODS && n < 6) nk[n++] = u;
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
