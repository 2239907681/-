#include "kmlink.h"
#include <string.h>

#define SYNC0 0xA5
#define SYNC1 0x5A

static uint16_t crc16(const uint8_t *p, size_t n)      // CRC-16/CCITT-FALSE
{
    uint16_t c = 0xFFFF;
    while (n--) {
        c ^= (uint16_t)(*p++ << 8);
        for (int i = 0; i < 8; i++) c = (c & 0x8000) ? (c << 1) ^ 0x1021 : c << 1;
    }
    return c;
}

static void put16(uint8_t *p, uint16_t v) { p[0] = v & 0xFF; p[1] = v >> 8; }
static uint16_t get16(const uint8_t *p) { return p[0] | (p[1] << 8); }

// [0..1] sync  [2] session  [3] seq  [4] mods  [5..10] keys  [11] buttons
// [12..13] x  [14..15] y  [16..17] wheel  [18] flags  [19] diag  [20..21] CRC([2..19])
void kmlink_encode(const kmlink_state_t *s, uint8_t o[KMLINK_FRAME_LEN])
{
    o[0] = SYNC0; o[1] = SYNC1;
    o[2] = s->session; o[3] = s->seq; o[4] = s->mods;
    memcpy(&o[5], s->keys, 6);
    o[11] = s->buttons;
    put16(&o[12], s->x); put16(&o[14], s->y); put16(&o[16], s->wheel);
    o[18] = s->flags; o[19] = s->diag;
    put16(&o[20], crc16(&o[2], 18));
}

// 丟掉開頭 skip 個 byte，再對齊到下一個可能的 sync
static void resync(kmlink_rx_t *rx, uint8_t skip)
{
    uint8_t i = skip;
    for (; i < rx->len; i++)
        if (rx->buf[i] == SYNC0 && (i + 1 == rx->len || rx->buf[i + 1] == SYNC1)) break;
    memmove(rx->buf, rx->buf + i, rx->len - i);
    rx->len -= i;
}

bool kmlink_feed(kmlink_rx_t *rx, uint8_t byte, kmlink_state_t *s)
{
    rx->buf[rx->len++] = byte;
    if (rx->len <= 2) { resync(rx, 0); return false; }
    if (rx->len < KMLINK_FRAME_LEN) return false;

    const uint8_t *b = rx->buf;
    if (get16(&b[20]) != crc16(&b[2], 18)) {
        rx->crc_errors++;
        resync(rx, 1);
        return false;
    }
    s->session = b[2]; s->seq = b[3]; s->mods = b[4];
    memcpy(s->keys, &b[5], 6);
    s->buttons = b[11];
    s->x = get16(&b[12]); s->y = get16(&b[14]); s->wheel = get16(&b[16]);
    s->flags = b[18]; s->diag = b[19];
    rx->len = 0;
    return true;
}
