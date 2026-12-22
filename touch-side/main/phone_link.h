// 手機連線看門狗：板子 → 手機這一段出問題時，自己「拔掉重插」一次（軟體斷開 D+ 再接上），不用使用者動手。
// 只做判斷，不碰 USB，所以能在電腦上測（tests/test_phone_link.c）。S3 和 P4 用同一份。
//   1. 一直沒連上：等 15、30、60 秒各重接一次，之後每 60 秒一次。間隔放長，是怕蘋果的「允許配件」提示還沒點就被打斷。
//   2. 連上了但觸控送不出去（手機不來拿）滿 3 秒：重接。連續 3 次都沒用就停手，等手機真的收到一筆再重新計算。
//   3. 手機睡著（suspend）不算故障，不動。B 板另外供電時拔掉手機看起來也是這樣，分不出來。
#pragma once
#include <stdbool.h>
#include <stdint.h>

#define PHONE_OFF_MS   300
#define PHONE_STUCK_MS 3000
#define PHONE_STUCK_TRIES 3

typedef enum { PHONE_KEEP, PHONE_CUT, PHONE_JOIN } phone_act_t;
typedef struct {
    uint32_t since, stuck_since, sent;
    uint16_t cuts;                              // 重接了幾次（給網頁看）
    uint8_t tries, stuck_tries;
    bool started, off, stuck;
} phone_link_t;

// linked = 手機已認到並設定好；asleep = 匯流排休眠；waiting = 有報告送不出去；sent = 手機累計收走幾筆
static inline phone_act_t phone_link_step(phone_link_t *p, uint32_t now, bool linked, bool asleep, bool waiting, uint32_t sent)
{
    static const uint32_t wait_ms[] = {15000, 30000, 60000};
    if (!p->started) { p->started = true; p->since = now; p->sent = sent; }
    if (p->off) {
        if (now - p->since < PHONE_OFF_MS) return PHONE_KEEP;
        p->off = false;
        p->since = now;
        return PHONE_JOIN;
    }
    if (sent != p->sent) { p->sent = sent; p->stuck = false; p->stuck_tries = 0; }
    bool cut = false;
    if (!linked) {
        p->stuck = false;
        if (now - p->since >= wait_ms[p->tries]) {
            if (p->tries < 2) p->tries++;
            cut = true;
        }
    } else {
        p->tries = 0;
        p->since = now;
        if (asleep || !waiting) p->stuck = false;
        else if (!p->stuck) { p->stuck = true; p->stuck_since = now; }
        else if (now - p->stuck_since >= PHONE_STUCK_MS && p->stuck_tries < PHONE_STUCK_TRIES) {
            p->stuck_tries++;
            cut = true;
        }
    }
    if (!cut) return PHONE_KEEP;
    p->stuck = false;
    p->off = true;
    p->since = now;
    p->cuts++;
    return PHONE_CUT;
}
