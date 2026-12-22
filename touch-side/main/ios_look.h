// iOS／iPadOS 多指防卡視角無感調度（大鳥映射同思路「視角自動抬手重落」＋ 配合 usb.c 雙墊底提前落定鎖住）：
// 1. 原因：iPadOS 18 +《和平精英》開啟輔助使用「縮放」時，若視角指已在滑動中才新落下第 3 指與空白處墊底指，
//    遊戲會把後落下的靜止觸點當成新的視角控制指，導致滑鼠怎麼滑視角都不動。
// 2. 五檔可調（預設 0 關閉，可於板端網頁切換：0 關閉／12 ms／18 ms／28 ms／45 ms）：
//    a) 0（關閉，預設）：不抬起視角指（僅保留 usb.c 雙墊底湊 4 指避開縮放三指手勢），一般遊戲預設使用墊底鍵即可。
//    b) 12 / 18 / 28 / 45 ms（《和平精英》專用）：當非視角按鍵數由 <2 增至 >=2 且視角指已在手機按住時，立即抬起視角指（連同 8ms USB 節流未送微位移一併保留於 carry_x/y），
//       待 USB 確認墊底落定且滿指定毫秒後，讓視角指往移動反側偏置單獨重落（留出 ~85% 行程），重落送達後僅等 4 ms 並在 12 ms 內線性補完位移。
#pragma once
#include <stdbool.h>
#include <stdint.h>
#include "mapper.h"

#define IOS_LOOK_RETAP_DEFAULT  0   // 預設檔位：0（關閉，僅用墊底鍵；《和平精英》再開 18ms 等檔位）
#define IOS_LOOK_SETTLE_MS      4   // 重落起點送達 USB 後到開始移動的間隔（跳過單指穩定的 18ms 按下停頓）
#define IOS_LOOK_CATCHUP_STEPS 12   // 分 12ms（跨兩份 8ms USB 報告）線性補完抬手期間位移，不瞬移

typedef struct {
    uint32_t settled_ms;
    uint32_t prev_pad_seq;
    float sent_px, sent_py;
    float step_px, step_py;
    uint16_t gap_ms;
    uint8_t prev_keys;
    uint8_t sent_slot, step_slot;
    bool lifting;
    bool settled;
    bool fast_settle;
    bool has_sent, step_down;
} ios_look_t;

static inline bool ios_look_retap_valid(uint8_t ms)
{
    return ms == 0 || ms == 12 || ms == 18 || ms == 28 || ms == 45;
}

static inline uint32_t ios_look_lead_for(uint8_t retap_ms)
{
    return retap_ms == 0 ? 0 : (retap_ms < 18 ? 8 : 12);
}

static inline bool ios_look_playing(const mapper_t *m)
{
    return m->game_mode && !m->cursor_active && !m->menu_active && !m->cursor_gap;
}

static inline uint8_t ios_non_look_count(const mapper_t *m, const profile_t *p)
{
    int first_btn = 2 + (p->look_mode == LOOK_RELAY);
    int limit = m->slot_limit && m->slot_limit < MAPPER_SLOTS ? m->slot_limit : MAPPER_SLOTS;
    uint8_t n = m->touch[0].down ? 1 : 0;
    for (int i = first_btn; i < limit; i++) n += m->touch[i].down ? 1 : 0;
    return n;
}

static inline bool ios_any_look_down(const mapper_t *m, const profile_t *p)
{
    return m->touch[1].down || (p->look_mode == LOOK_RELAY && m->touch[2].down);
}

static inline void ios_lift_look_slots(mapper_t *m, const profile_t *p, uint32_t now)
{
    m->touch[1].down = false;
    if (p->look_mode == LOOK_RELAY) m->touch[2].down = false;
    m->relay = false;
    m->look_lifting = true;
    m->look_lift_ms = now;
}

// 取代直接呼叫 mapper_step（僅在 usb_ios() 為真時呼叫；Android 仍直接走原生 mapper_step）
static inline void ios_look_step(ios_look_t *s, mapper_t *m, const profile_t *p,
                                 const kmlink_state_t *in, uint32_t now,
                                 uint8_t retap_ms, bool lift_settled,
                                 uint32_t dummy_wait_ms, bool look_reported, uint32_t pad_seq)
{
    if (retap_ms == 0) {
        if (s->lifting) {
            m->look_lifting = false;
            if (m->bag_look == 3) m->bag_look = 0;
            m->look_rejoin = true;
        }
        m->suppress_relay = false;
        *s = (ios_look_t){.prev_pad_seq = pad_seq};
        mapper_step(m, p, in, now);
        return;
    }

    if (pad_seq != s->prev_pad_seq) {
        s->prev_pad_seq = pad_seq;
        s->has_sent = s->step_down;
        s->sent_slot = s->step_slot;
        s->sent_px = s->step_px;
        s->sent_py = s->step_py;
    }

    if (s->lifting) {
        if (!m->look_lifting || !ios_look_playing(m)) {
            s->lifting = false;
            s->settled = false;
        } else {
            if (!s->settled && lift_settled) {
                s->settled = true;
                s->settled_ms = now;
            }
            if (s->settled && (uint32_t)(now - s->settled_ms) >= s->gap_ms) {
                s->lifting = false;
                s->settled = false;
                s->fast_settle = true;
                m->look_lifting = false;
                if (m->bag_look == 3) m->bag_look = 0;
                m->look_rejoin = true;          // 往移動反側偏置起點，留出 ~85% 視角框行程
            } else {
                m->look_lift_ms = now;          // 持續延長抬起計時，期間滑鼠位移完整累加於 carry_x/y
            }
        }
    }

    if (s->fast_settle) {
        if (!ios_look_playing(m)) {
            s->fast_settle = false;
        } else if (ios_any_look_down(m, p) && look_reported &&
                   (uint32_t)(now - m->look_press_ms) >= IOS_LOOK_SETTLE_MS) {
            if ((uint32_t)(now - m->look_press_ms) < 18) m->look_press_ms = now - 18;
            m->catchup_steps = IOS_LOOK_CATCHUP_STEPS;
            s->fast_settle = false;
        }
    }

    bool was_look_down = ios_any_look_down(m, p);
    bool valid_delta = m->has_base && m->session == in->session;
    float saved_cx = m->carry_x;
    float saved_cy = m->carry_y;
    if (was_look_down && !m->look_lifting && s->has_sent && s->sent_slot == m->look_slot) {
        saved_cx += m->look_px - s->sent_px;
        saved_cy += m->look_py - s->sent_py;
    }
    if (valid_delta) {
        saved_cx += (int16_t)(in->x - m->base_x) * (p->sens_x / 256.0f);
        saved_cy += (int16_t)(in->y - m->base_y) * (p->sens_y / 256.0f);
    }

    // 單按 1 個方向鍵（如 W）且墊底指尚未鎖定時，雙指接力重疊會湊出「1 方向鍵 + 2 視角指 = 3 指」，
    // 迫使 send_pad 在視角滑動半途拍下 PAD_DUMMY 而搶走《和平精英》視角；此時暫改走無丟失位移的快速單指換手
    bool was_wrap_lifting = m->look_lifting && !s->lifting;
    m->suppress_relay = (p->look_mode == LOOK_RELAY && dummy_wait_ms > 0 && s->prev_keys == 1);

    mapper_step(m, p, in, now);
    m->suppress_relay = false;
    if (was_wrap_lifting && !m->look_lifting) s->fast_settle = true;

    if (!ios_look_playing(m)) {
        uint32_t seq = s->prev_pad_seq;
        *s = (ios_look_t){.prev_pad_seq = seq};
        return;
    }

    uint8_t keys = ios_non_look_count(m, p);

    // 若在無按鍵雙指接力重疊中途（兩根視角指同時按著）突然按下第 1 個方向鍵，立即完成視角交接退回單根視角指，避免湊成 3 指觸發半途補墊底
    if (p->look_mode == LOOK_RELAY && keys == 1 && dummy_wait_ms > 0 && m->touch[1].down && m->touch[2].down) {
        uint8_t old_s = m->look_slot, new_s = old_s == 1 ? 2 : 1;
        if (!m->relay_moving && p->screen_w && p->screen_h) {
            m->carry_x += m->look_px - m->relay_ax;
            m->carry_y += m->look_py - m->relay_ay;
            m->look_press_ms = m->relay_ms;
        }
        m->touch[old_s].down = false;
        m->look_slot = new_s;
        m->look_px = m->touch[new_s].x * p->screen_w;
        m->look_py = m->touch[new_s].y * p->screen_h;
        m->relay = false;
        m->relay_moving = false;
        m->relay_ms = now;
        m->catchup_steps = IOS_LOOK_CATCHUP_STEPS;
    }

    if (s->lifting && keys < 2) {
        s->lifting = false;
        s->settled = false;
        s->fast_settle = true;
        m->look_lifting = false;
        if (m->bag_look == 3) m->bag_look = 0;
        m->look_rejoin = true;
    }

    uint32_t lead_ms = ios_look_lead_for(retap_ms);
    if (!s->lifting && keys >= 2 && ios_any_look_down(m, p) && (s->prev_keys < 2 || dummy_wait_ms > 0)) {
        uint16_t wait = (was_look_down || look_reported)
                        ? retap_ms
                        : (uint16_t)(dummy_wait_ms ? dummy_wait_ms : lead_ms);
        ios_lift_look_slots(m, p, now);
        m->carry_x = saved_cx;
        m->carry_y = saved_cy;
        s->lifting = true;
        s->settled = false;
        s->fast_settle = false;
        s->has_sent = false;
        s->gap_ms = wait;
    }

    s->prev_keys = keys;
    s->step_down = m->touch[m->look_slot].down;
    s->step_slot = m->look_slot;
    s->step_px = m->look_px;
    s->step_py = m->look_py;
}
