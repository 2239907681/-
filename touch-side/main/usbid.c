#include "usbid.h"
#include <stdio.h>
#include <string.h>

#define MAGIC 0x31444955u                   // "UID1"，改格式時換掉

static uint32_t sum(const usbid_rec_t *r)
{
    uint32_t h = 2166136261u ^ r->magic;
    for (int i = 0; i < 8; i++) h = (h ^ r->rnd[i]) * 16777619u;
    return h;
}

bool usbid_ok(const usbid_rec_t *r) { return r->magic == MAGIC && r->check == sum(r); }

void usbid_seal(usbid_rec_t *r, const uint8_t rnd[8])
{
    r->magic = MAGIC;
    memcpy(r->rnd, rnd, 8);
    r->check = sum(r);
}

unsigned usbid_pair_index(const usbid_rec_t *r, unsigned count, bool rotate)
{
    if (!rotate || count < 2) return 0;
    unsigned sample = ((unsigned)r->rnd[0] << 8) | r->rnd[1];
    return (sample * count) >> 16;
}

void usbid_labels(usbid_labels_t *out, unsigned mask, const usbid_rec_t *r)
{
    if (mask & ID_BIT(ID_MAKER))
        snprintf(out->maker, sizeof out->maker, "CHY Lab %02X%02X", r->rnd[0], r->rnd[1]);
    else strcpy(out->maker, "CHY Lab");
    if (mask & ID_BIT(ID_INTERFACE))
        snprintf(out->interface, sizeof out->interface, "Config %02X%02X", r->rnd[2], r->rnd[3]);
    else strcpy(out->interface, "Config");
    // 只改 1.2x 的最後一位 BCD。APP 和 Windows 透過 FW_BUILD 判斷更新。
    out->revision = 0x0120 + ((mask & ID_BIT(ID_REVISION)) ? 1 + r->rnd[4] % 9 : 0);
}

void usbid_product(char out[USBID_NAME_LEN + 1], const usbid_rec_t *r)
{
    snprintf(out, USBID_NAME_LEN + 1, "HYA%02X%02X", r->rnd[0], r->rnd[1]);
}

void usbid_serial(char out[USBID_LEN + 1], const usbid_rec_t *r)
{
    out[0] = 'B';
    out[1] = '-';
    for (int i = 0; i < 8; i++) snprintf(out + 2 + 2 * i, 3, "%02X", r->rnd[i]);
}

bool usbid_query(uint8_t type, uint8_t request, uint16_t value, uint16_t index, uint16_t length)
{
    return type == 0xC0 && request == USBID_REQ && !value && !index && length == USBID_INFO;
}

void usbid_seed(uint8_t out[USBID_SEED], const uint8_t mac[6])
{
    memcpy(out, "CHY-B-v1", 8);
    memcpy(out + 8, mac, 6);
}

void usbid_info(uint8_t out[USBID_INFO], uint8_t board, bool ios, bool fresh, uint8_t proto, const uint8_t digest[12])
{
    const uint8_t head[12] = {'C', 'H', 'Y', 'B', 1, USBID_INFO, board, ios, fresh, proto};
    memcpy(out, head, 12);
    memcpy(out + 12, digest, 12);
}
