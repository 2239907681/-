#include "hand.h"

static uint16_t u16(const uint8_t *p) { return p[0] | p[1] << 8; }

// s[from..to) 的時間中位數（偶數條取中間兩條的平均）
static uint16_t median_ms(const hand_t *h, int from, int to)
{
    uint16_t v[HAND_MAX];
    int n = 0;
    for (int i = from; i < to; i++) {
        uint16_t x = h->s[i].ms;
        int j = n++;
        for (; j > 0 && v[j - 1] > x; j--) v[j] = v[j - 1];
        v[j] = x;
    }
    return n % 2 ? v[n / 2] : (v[n / 2 - 1] + v[n / 2]) / 2;
}

bool hand_parse(const uint8_t *d, size_t len, hand_t *out)
{
    if (len < HAND_HEADER || d[0] != 'H' || d[1] != 'D' || d[2] != 2) return false;
    uint8_t n = d[3];
    if (n > HAND_MAX || len != HAND_HEADER + (size_t)n * HAND_STROKE_LEN) return false;
    uint16_t dr = u16(d + 8), dms = u16(d + 10);
    uint16_t pms = u16(d + 12), tms = u16(d + 14);
    if (dr > 1000 || (dms && (dms < 40 || dms > 5000))) return false;
    if ((pms && (pms < 30 || pms > 1000)) || (tms && (tms < 20 || tms > 1000))) return false;
    for (int i = 0; i < n; i++) {
        const uint8_t *p = d + HAND_HEADER + i * HAND_STROKE_LEN;
        if (p[0] > HAND_TURN || p[1] < 5 || p[2] < 10) return false;
        if (i && p[0] < d[HAND_HEADER + (i - 1) * HAND_STROKE_LEN]) return false;   // 推出在前
    }
    out->id = d[4] | d[5] << 8 | d[6] << 16 | (uint32_t)d[7] << 24;
    out->n = n;
    out->n_push = out->n_turn = 0;
    out->drift_r = dr / 10000.f;
    out->drift_ms = dms;
    for (int i = 0; i < n; i++) {
        const uint8_t *p = d + HAND_HEADER + i * HAND_STROKE_LEN;
        hand_stroke_t *s = &out->s[i];
        s->type = p[0];
        s->ms = p[1] * 4;
        s->dist = p[2] / 100.f;
        for (int k = 0; k < HAND_POINTS; k++) {
            s->along[k] = p[3 + k] / 200.f;
            s->side[k] = (int8_t)p[3 + HAND_POINTS + k] / 400.f;
        }
        if (s->type == HAND_PUSH) out->n_push++; else out->n_turn++;
    }
    out->push_scale = pms && out->n_push ? pms / (float)median_ms(out, 0, out->n_push) : 1;
    out->turn_scale = tms && out->n_turn ? tms / (float)median_ms(out, out->n_push, out->n) : 1;
    return true;
}
