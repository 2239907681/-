// USB 序號與認板查詢（touch-side/main/usbid.c）
#include <assert.h>
#include <stdio.h>
#include <string.h>
#include "usbid.h"
#include "usb_pairs.h"

int main(void)
{
    usbid_rec_t r;
    memset(&r, 0, sizeof r);
    assert(!usbid_ok(&r));                              // 斷電後的 RTC 記憶體：全 0、全 FF、亂數都不能當成有效
    memset(&r, 0xFF, sizeof r);
    assert(!usbid_ok(&r));
    const uint8_t rnd[8] = {0x00, 0x1A, 0xFF, 0x7F, 0x80, 0x05, 0xC3, 0x9E};
    usbid_seal(&r, rnd);
    assert(usbid_ok(&r));
    for (size_t i = 0; i < sizeof r; i++) for (int b = 0; b < 8; b++) {   // 壞一個 bit 就作廢
        usbid_rec_t x = r;
        ((uint8_t *)&x)[i] ^= 1 << b;
        assert(!usbid_ok(&x));
    }
    char s[USBID_LEN + 1];
    usbid_serial(s, &r);
    assert(strlen(s) == USBID_LEN && !strcmp(s, "B-001AFF7F8005C39E"));

    char name[USBID_NAME_LEN + 1];
    usbid_product(name, &r);
    assert(!strcmp(name, "HYA001A"));
    for (unsigned i = 0; i <= 0xffff; i++) {
        usbid_rec_t code = {.rnd = {i >> 8, i & 255}};
        usbid_product(name, &code);
        assert(strlen(name) == 7 && !strncmp(name, "HYA", 3));
        unsigned v;
        assert(sscanf(name + 3, "%x", &v) == 1 && v == i);
    }
    assert(usb_pair_mode(0x303a,0x1001)==-1);
    for (unsigned j=0;j<USB_PAIR_COUNT;j++) {
        int a=usb_pair_mode(usb_pairs[j].vid,usb_pairs[j].android); assert(a==0 || a==3);
        int i=usb_pair_mode(usb_pairs[j].vid,usb_pairs[j].ios); assert(i==1 || i==3);
    }
    unsigned hits[3]={0};
    for (unsigned j=0;j<65536;j++) {
        usbid_rec_t x={.rnd={j>>8,j&255}};
        assert(!usbid_pair_index(&x,3,false) && !usbid_pair_index(&x,1,true));
        unsigned k=usbid_pair_index(&x,3,true);
        assert(k<3);
        hits[k]++;
    }
    for (unsigned j=0;j<3;j++) assert(hits[j]>=21845 && hits[j]<=21846);
    // 六個開關的全部組合。真實韌體版本不依賴 USB bcdDevice。
    for (unsigned mask = 0; mask < ID_BIT(ID_COUNT); ++mask) {
        for (int v = 0; v < 256; ++v) {
            usbid_rec_t sample = r;
            sample.rnd[4] = v;
            usbid_labels_t fields;
            usbid_labels(&fields, mask, &sample);
            assert(!strcmp(fields.maker, mask & ID_BIT(ID_MAKER) ? "CHY Lab 001A" : "CHY Lab"));
            assert(!strcmp(fields.interface, mask & ID_BIT(ID_INTERFACE) ? "Config FF7F" : "Config"));
            if (mask & ID_BIT(ID_REVISION)) assert(fields.revision >= 0x0121 && fields.revision <= 0x0129);
            else assert(fields.revision == 0x0120);
        }
    }

    assert(usbid_query(0xC0, 0x4E, 0, 0, 24));
    assert(!usbid_query(0x40, 0x4E, 0, 0, 24));          // 方向、接收者、參數、長度不對都拒絕
    assert(!usbid_query(0xC1, 0x4E, 0, 0, 24));
    assert(!usbid_query(0x80, 0x4E, 0, 0, 24));
    assert(!usbid_query(0xC0, 0x4D, 0, 0, 24) && !usbid_query(0xC0, 0x44, 0, 0, 24));
    assert(!usbid_query(0xC0, 0x4E, 1, 0, 24) && !usbid_query(0xC0, 0x4E, 0, 1, 24));
    assert(!usbid_query(0xC0, 0x4E, 0, 0, 23) && !usbid_query(0xC0, 0x4E, 0, 0, 64) && !usbid_query(0xC0, 0x4E, 0, 0, 0));

    const uint8_t mac[6] = {0x00, 0x11, 0x22, 0x33, 0x44, 0x55};
    const uint8_t want[USBID_SEED] = {0x43, 0x48, 0x59, 0x2D, 0x42, 0x2D, 0x76, 0x31, 0x00, 0x11, 0x22, 0x33, 0x44, 0x55};
    uint8_t seed[USBID_SEED];
    usbid_seed(seed, mac);
    assert(!memcmp(seed, want, sizeof want));
    const uint8_t dig[12] = {0x47, 0xB0, 0xA6, 0x64, 0xFF, 0x14, 0xB6, 0x1A, 0x96, 0xD0, 0x6A, 0xC4};
    const uint8_t head[12] = {'C', 'H', 'Y', 'B', 1, 24, 2, 1, 1, 3, 0, 0};
    uint8_t info[USBID_INFO];
    usbid_info(info, 2, true, true, 3, dig);
    assert(!memcmp(info, head, 12) && !memcmp(info + 12, dig, 12));
    puts("USB 序號測試通過");
    return 0;
}
