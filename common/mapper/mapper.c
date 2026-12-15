#include "mapper.h"
#include <math.h>
#include <string.h>

#define JOY_START_PX   20.f     // 輪盤每次按下的起始點在中心這個半徑內隨機（設定畫面像素），同一個點按太多次有些遊戲會不認
#define JOY_START_R    .15f     // 且不超過輪盤半徑的這個比例，固定輪盤的遊戲推的方向最多偏約 8°
#define JOY_PUSH_MIN_MS 90      // 從中心推到底的時間，每次按下在此範圍內隨機
#define JOY_PUSH_MAX_MS 120
#define JOY_TURN_MS    40       // 改向時每移動一個輪盤半徑的時間
#define JOY_BOW_MIN    .06f     // 拖動軌跡的側向弧度（相對行程），左右方向隨機
#define JOY_BOW_MAX    .12f
#define JOY_RETURN_MS  60       // 奔跑中放開方向鍵，先拉回中心的時間
#define JOY_CENTER_MS  20       // 回到中心後停多久再抬起（略多於 60fps 一幀），避免遊戲鎖定自動奔跑
#define JOY_WANDER_PX  5.f      // 推到底後的微動範圍半徑（設定畫面像素），0 = 關閉
#define JOY_WANDER_R   .04f     // 微動範圍不超過輪盤半徑的這個比例
#define JOY_WANDER_MIN_MS 70    // 每段微動的時間範圍
#define JOY_WANDER_MAX_MS 160
#define LOOK_IDLE_MS   300      // 鼠標停多久後抬起視角手指
#define LOOK_LIFT_MS   12       // 到邊界後抬起多久再按下；太短遊戲可能看不到抬起
#define LOOK_SETTLE_MS 4        // 按下後停多久才移動，避免按下和位移被併成一步而丟失
#define STEADY_MS      18       // 穩定模式：抬起、按下各停這麼久（略多於 60fps 一幀）
#define LOOK_BIAS      .35f     // 換手起點離中心多遠（相對區域大小）
#define RELAY_MARGIN   .12f     // 離邊緣多近開始接力（最小值，速度快時自動加大）
#define RELAY_MS       24       // 重疊時間上限，也用來估算要提前多遠開始接力
#define RELAY_SHORT_MS 12       // 每次接力的重疊時間在 RELAY_SHORT_MS..RELAY_MS 之間隨機；快到邊界時提前交接
#define RELAY_MIN_MS    4       // 留時間讓手機收到按下和抬起
#define CATCHUP_STEPS  12       // 分攤換手積壓，當前輸入仍即時送出
#define MIN_TAP_MS     25       // 點擊至少按住多久，避免低幀率遊戲漏掉
#define TAP_GAP_MS     20       // 同一個按鍵抬起後至少隔多久再按下（略多於 60fps 一幀），遊戲才看得到抬起
#define REPEAT_MIN_MS  (MIN_TAP_MS + TAP_GAP_MS)
#define SWIPE_MS       120
#define MENU_HOLD_MS   200      // 多功能鍵按住超過這個時間，鼠標改為拖動它的手指
#define CURSOR_OFFSET_PX 2.f    // 游標點擊的隨機偏移半徑
#define FIRST_TAP_SLOT 2

static float frac(uint16_t v) { return v / 65535.0f; }
static float clampf(float v, float lo, float hi) { return v < lo ? lo : v > hi ? hi : v; }

void mapper_init(mapper_t *m)
{
    memset(m, 0, sizeof *m);
    m->cursor_x = m->cursor_y = .5f;
    m->game_mode = true;
    m->slot_limit = MAPPER_SLOTS;
    m->relay_min = RELAY_MIN_MS;
    m->catchup_window = CATCHUP_STEPS;
    m->relay_short = RELAY_SHORT_MS;
    m->relay_long = RELAY_MS;
    mapper_release(m);
}

static void reset_look(mapper_t *m);

void mapper_release(mapper_t *m)
{
    memset(m->touch, 0, sizeof m->touch);
    memset(m->node, 0, sizeof m->node);
    for (int i = 0; i < PROFILE_MAX_NODES; i++) m->node[i].slot = -1;
    m->cursor_active = m->cursor_on = m->suppress_left = m->cursor_gap = m->left_prev = m->menu_active = false;
    m->sprint_latched = m->shift_prev = false;
    m->joy_ta = m->joy_tb = -1;
    reset_look(m);
    m->joy_px = m->joy_py = 0;
}

static void reset_look(mapper_t *m)
{
    m->look_lifting = m->look_rejoin = m->relay = false;
    m->catchup_steps = 0;
    m->look_slot = 1;
    m->look_vx = m->look_vy = m->look_fx = m->look_fy = 0;
    m->carry_x = m->carry_y = 0;
}

bool mapper_code_down(const kmlink_state_t *in, uint8_t c)
{
    if (c == CODE_NONE) return false;
    if (c >= 0xE0 && c <= 0xE7) return in->mods >> (c - 0xE0) & 1;
    if (c >= CODE_MOUSE_LEFT && c <= CODE_MOUSE_FORWARD) return in->buttons >> (c - CODE_MOUSE_LEFT) & 1;
    if (c >= 0xE8) return false;
    for (int i = 0; i < 6; i++) if (in->keys[i] == c) return true;
    return false;
}

void mapper_to_panel(uint8_t rot, float x, float y, float *px, float *py)
{
    switch (rot) {
    case 1: *px = 1 - y; *py = x; break;
    case 2: *px = 1 - x; *py = 1 - y; break;
    case 3: *px = y; *py = 1 - x; break;
    default: *px = x; *py = y; break;
    }
}

bool panel_map_parse(const uint8_t *d, uint16_t len, panel_map_t *m)
{
    if (len != PANEL_MAP_LEN || d[0] > 3) return false;
    float v[4];
    for (int i = 0; i < 4; i++) v[i] = (int16_t)(d[1 + 2 * i] | d[2 + 2 * i] << 8) / 16384.0f;
    if (v[2] < .05f || v[3] < .05f) return false;
    *m = (panel_map_t){d[0], v[0], v[1], v[2], v[3]};
    return true;
}

void panel_map_apply(const panel_map_t *m, float x, float y, float *px, float *py)
{
    mapper_to_panel(m->rotation, m->x + x * m->w, m->y + y * m->h, px, py);
}

// 每段接觸只取一次圓內偏移。單位為畫面像素，避免寬高比拉伸。
static float offset_sample(mapper_t *m)
{
    m->offset_seed = m->offset_seed * 1664525u + 1013904223u;
    return (m->offset_seed >> 8) / 8388608.0f - 1.0f;
}

static void disc_sample(mapper_t *m, float *x, float *y)
{
    do {
        *x = offset_sample(m);
        *y = offset_sample(m);
    } while (*x * *x + *y * *y > 1);
}

static void contact_offset(mapper_t *m, const profile_t *p, float radius, float *dx, float *dy)
{
    float x, y;
    disc_sample(m, &x, &y);
    *dx = x * radius / p->screen_w;
    *dy = y * radius / p->screen_h;
}

// 從目前位置開始一段移動。bow 為側向弧度（相對行程），0 = 直線。
static void joy_segment(mapper_t *m, float gx, float gy, float bow, uint32_t len, uint32_t now)
{
    m->joy_fx = m->joy_px; m->joy_fy = m->joy_py;
    m->joy_gx = gx; m->joy_gy = gy;
    m->joy_bow = bow;
    m->joy_seg_ms = now;
    m->joy_seg_len = len ? len : 1;
    m->joy_ta = m->joy_tb = -1;
    m->joy_arc = false;
}

static uint32_t random_ms(mapper_t *m, uint32_t lo, uint32_t hi)
{
    offset_sample(m);
    return lo + (m->offset_seed >> 8) % (hi - lo + 1);
}

static bool hand_ready(const mapper_t *m) { return m->hand && m->hand->n_push; }
static float wrap_angle(float a) { while (a > 3.14159265f) a -= 6.2831853f; while (a < -3.14159265f) a += 6.2831853f; return a; }

// 用手勢模型走這段：同類型（從中心推出／按住時轉向）裡隨機挑兩條、隨機比例混合，時間依行程長短縮放再微調 ±8%。
// (tx, ty) 是按鍵的方向；從中心推出時照模型的行程決定推多遠（可能到圈外），轉向保持原本的距離，奔跑時照奔跑鈕。
// 選好後呼叫 joy_segment 開始，回傳 false 表示沒有模型（不取亂數，舊行為和亂數序列都不變）。
static bool hand_segment(mapper_t *m, float tx, float ty, bool sprint, uint32_t min_len, uint32_t now)
{
    if (!hand_ready(m)) return false;
    const hand_t *h = m->hand;
    float fx = m->joy_px, fy = m->joy_py;
    bool turn = h->n_turn && hypotf(fx, fy) > .5f;
    int base = turn ? h->n_push : 0, cnt = turn ? h->n_turn : h->n_push;
    int a = base + (int)random_ms(m, 0, cnt - 1), b = base + (int)random_ms(m, 0, cnt - 1);
    float w = (offset_sample(m) + 1) / 2, ref = h->s[a].dist * (1 - w) + h->s[b].dist * w;
    if (!turn) m->joy_reach = clampf(ref, 1, 1.6f);
    float k = sprint ? 1 : m->joy_reach, gx = tx * k, gy = ty * k;
    float ex = gx - fx, ey = gy - fy, d = hypotf(ex, ey);
    if (d < 1e-3f) return false;
    float ms = (h->s[a].ms * (1 - w) + h->s[b].ms * w) * (turn ? h->turn_scale : h->push_scale);
    ms *= clampf(sqrtf(d / fmaxf(ref, .1f)), .5f, 2) * (1 + .08f * offset_sample(m));
    uint32_t len = (uint32_t)clampf(ms, 20, 1500);
    joy_segment(m, gx, gy, 0, len > min_len ? len : min_len, now);
    m->joy_ta = (int8_t)a; m->joy_tb = (int8_t)b; m->joy_tw = w;
    // 轉向的側向以遠離輪盤中心為正：換算成這段的 (-ey, ex) 方向
    m->joy_tside = !turn || (-ey * (fx + gx) + ex * (fy + gy)) >= 0 ? 1 : -1;
    return true;
}

// 模型軌跡在時間 u（0..1）的位置，along／side 相對這段的行程
static void hand_at(const mapper_t *m, float u, float *along, float *side)
{
    const hand_stroke_t *s[2] = {&m->hand->s[m->joy_ta], &m->hand->s[m->joy_tb]};
    float f = clampf(u, 0, 1) * HAND_POINTS, t, k[2] = {1 - m->joy_tw, m->joy_tw};
    int i = (int)f;
    if (i >= HAND_POINTS) i = HAND_POINTS - 1;
    t = f - i;
    *along = *side = 0;
    for (int j = 0; j < 2; j++) {
        float a0 = i ? s[j]->along[i - 1] : 0, s0 = i ? s[j]->side[i - 1] : 0;
        *along += k[j] * (a0 + (s[j]->along[i] - a0) * t);
        *side += k[j] * (s0 + (s[j]->side[i] - s0) * t);
    }
}

// 推到底後的下一段微動。範圍是與 (tx, ty)（按住的位置）內切的小圓，所以不會比按住的位置推得更遠。
// 有手勢模型時改用錄到的漂移半徑和速度（按住時的真實手抖，比內建微動小、慢）。
static void joy_wander_next(mapper_t *m, float tx, float ty, float radius, uint32_t now)
{
    float x, y, gx, gy, in = 1 - radius / hypotf(tx, ty);
    do {                                                  // 太近的點不要，避免看起來又停住
        disc_sample(m, &x, &y);
        gx = tx * in + x * radius;
        gy = ty * in + y * radius;
    } while (hypotf(gx - m->joy_px, gy - m->joy_py) < radius * .6f);
    uint32_t ms = hand_ready(m) ? m->hand->drift_ms : 0;
    joy_segment(m, gx, gy, 0, ms ? random_ms(m, ms * 7 / 10, ms * 13 / 10) : random_ms(m, JOY_WANDER_MIN_MS, JOY_WANDER_MAX_MS), now);
}

static float random_bow(mapper_t *m)
{
    float s = offset_sample(m), bow = JOY_BOW_MIN + fabsf(s) * (JOY_BOW_MAX - JOY_BOW_MIN);
    return s < 0 ? -bow : bow;
}

// 這次按下的輪盤中心。有隨機框時，在框往內縮一個半徑的範圍裡均勻取一點，整個輪盤都在框內；
// 框比輪盤小時用框的中心。沒有隨機框時不取亂數，舊鍵位的行為和亂數序列都不變。
static void joy_center(mapper_t *m, const profile_t *p)
{
    m->joy_cx = frac(p->joy_x);
    m->joy_cy = frac(p->joy_y);
    if (!p->joy_range_w || !p->joy_range_h) return;
    float ry = frac(p->joy_r), rx = ry * p->screen_h / p->screen_w;
    float x = frac(p->joy_range_x), y = frac(p->joy_range_y), w = frac(p->joy_range_w), h = frac(p->joy_range_h);
    float lo_x = x + rx, hi_x = x + w - rx, lo_y = y + ry, hi_y = y + h - ry;
    if (hi_x < lo_x) lo_x = hi_x = x + w / 2;
    if (hi_y < lo_y) lo_y = hi_y = y + h / 2;
    float u = (offset_sample(m) + 1) / 2, v = (offset_sample(m) + 1) / 2;
    m->joy_cx = clampf(lo_x + u * (hi_x - lo_x), fminf(rx, .5f), fmaxf(1 - rx, .5f));
    m->joy_cy = clampf(lo_y + v * (hi_y - lo_y), fminf(ry, .5f), fmaxf(1 - ry, .5f));
}

static void step_joystick(mapper_t *m, const profile_t *p, const kmlink_state_t *in, uint32_t now)
{
    float tx = mapper_code_down(in, p->joy_right) - mapper_code_down(in, p->joy_left);
    float ty = mapper_code_down(in, p->joy_down) - mapper_code_down(in, p->joy_up);
    touch_t *t = &m->touch[0];
    float r = frac(p->joy_r) * p->screen_h;
    bool idle = tx == 0 && ty == 0, returning = t->down && m->joy_tx == 0 && m->joy_ty == 0;
    bool shift = (in->mods & 0x22) != 0;                 // 左右 Shift
    // 切換奔跑：按一下 Shift 鎖定，之後每次按 W（含 WA、WD）都推到奔跑鈕，停下來再走也一樣；再按一下 Shift 才取消。
    // 原本停下來就自動取消：換方向時只要有一瞬間沒按方向鍵就會掉回走路
    if (p->sprint_toggle && shift && !m->shift_prev) m->sprint_latched = !m->sprint_latched;
    m->shift_prev = shift;
    bool sprint = p->sprint_toggle ? m->sprint_latched : shift;
    if (!t->down && !idle) joy_center(m, p);                // 按住期間不再換位置，否則輪盤會漂移
    if (idle) {
        // 在輪盤內直接抬起；在奔跑鈕附近抬起可能鎖定自動奔跑，所以先拉回中心
        if (t->down && !returning && m->joy_sprint) {
            joy_segment(m, 0, 0, random_bow(m), JOY_RETURN_MS, now);
            m->joy_tx = m->joy_ty = 0;
            m->joy_sprint = false;
        } else if (!returning || now - m->joy_seg_ms >= JOY_RETURN_MS + JOY_CENTER_MS) {
            t->down = false;
            m->joy_px = m->joy_py = 0;
            return;
        }
    }
    bool sprinting = false;
    if (idle) {
    } else if (p->sprint_percent && ty < 0 && sprint && r > 0) {
        // 左右 Shift + 前進：同一根手指拖到輪盤正上方的奔跑鈕。同時按左右鍵時，觸點保持奔跑距離、
        // 繞輪盤中心往側邊轉 sprint_angle 度，遊戲依觸點相對輪盤中心的方向斜跑
        float reach = fmaxf(1, fminf(p->sprint_percent / 100.f, m->joy_cy * p->screen_h / r));
        float a = (tx != 0) * p->sprint_angle * 0.0174533f;
        tx = tx * reach * sinf(a);
        ty = -reach * cosf(a);
        sprinting = true;
    } else if (tx != 0 && ty != 0) {
        tx *= 0.7071f; ty *= 0.7071f;
    }
    bool press = !t->down;
    if (press) {
        m->joy_reach = 1;
        contact_offset(m, p, fminf(JOY_START_PX, r * JOY_START_R), &m->joy_dx, &m->joy_dy);
        m->joy_px = m->joy_py = 0;                        // 一定從中心按下
    }
    if (press || (returning && !idle)) m->joy_push_end = now + random_ms(m, JOY_PUSH_MIN_MS, JOY_PUSH_MAX_MS);
    if (press || tx != m->joy_tx || ty != m->joy_ty) {
        // 起步或改向：從目前位置沿弧線走到新方向。起步途中改向（如 W 後緊接 D）不會縮短推出時間
        uint32_t len = (uint32_t)(hypotf(tx - m->joy_px, ty - m->joy_py) * JOY_TURN_MS);
        int32_t rest = (int32_t)(m->joy_push_end - now);
        if (hand_ready(m)) {
            // 起步途中改向：剩下的推出時間照舊不縮短
            bool fresh = press || (returning && !idle);
            hand_segment(m, tx, ty, sprinting, !fresh && rest > 0 && rest <= 1500 ? (uint32_t)rest : 0, now);
            if (fresh) m->joy_push_end = now + m->joy_seg_len;
        } else {
            if (rest > 0 && rest <= JOY_PUSH_MAX_MS && (uint32_t)rest > len) len = rest;
            // 按住時改向（如 WA 換成 W）：沿圓弧轉過去，手指一直在輪盤邊上，方向平順地轉；掉頭（超過 135°）才切過中心
            float rf = hypotf(m->joy_px, m->joy_py), rg = hypotf(tx, ty);
            float turn = rf > .5f && rg > .5f ? fabsf(wrap_angle(atan2f(ty, tx) - atan2f(m->joy_py, m->joy_px))) : 9;
            bool arc = !press && !(returning && !idle) && turn <= 2.5f;   // 135° 加上微動的偏差
            joy_segment(m, tx, ty, arc ? 0 : random_bow(m), len, now);
            m->joy_arc = arc;
        }
        m->joy_tx = tx; m->joy_ty = ty;
        m->joy_hx = m->joy_gx; m->joy_hy = m->joy_gy;
        m->joy_sprint = sprinting;
    }
    if (now - m->joy_seg_ms >= m->joy_seg_len) {
        m->joy_px = m->joy_gx; m->joy_py = m->joy_gy;
        // 按住不放：在目標附近持續緩動，讓遊戲一直收到移動事件
        float wander = hand_ready(m) ? fminf(m->hand->drift_r, JOY_WANDER_R) : r > 0 ? fminf(JOY_WANDER_PX / r, JOY_WANDER_R) : 0;
        if (wander > 0 && !idle) joy_wander_next(m, m->joy_hx, m->joy_hy, wander, now);
    } else {
        float u = (now - m->joy_seg_ms) / (float)m->joy_seg_len, k = u * u * (3 - 2 * u);
        float ex = m->joy_gx - m->joy_fx, ey = m->joy_gy - m->joy_fy, side = 4 * k * (1 - k) * m->joy_bow;
        if (m->joy_ta >= 0 && hand_ready(m) && m->joy_ta < m->hand->n && m->joy_tb < m->hand->n) {
            hand_at(m, u, &k, &side);
            side *= m->joy_tside;
        }
        float x = m->joy_fx + k * ex - side * ey, y = m->joy_fy + k * ey + side * ex;
        if (m->joy_arc) {                                  // 沿圓弧：角度和半徑一起內插
            float rf = hypotf(m->joy_fx, m->joy_fy), rg = hypotf(m->joy_gx, m->joy_gy), af = atan2f(m->joy_fy, m->joy_fx);
            float a = af + wrap_angle(atan2f(m->joy_gy, m->joy_gx) - af) * k, rr = rf + (rg - rf) * k;
            x = rr * cosf(a); y = rr * sinf(a);
        }
        // 弧線不超出輪盤；進出奔跑鈕時以起終點較遠的一端為限
        float limit = fmaxf(1, fmaxf(hypotf(m->joy_fx, m->joy_fy), hypotf(m->joy_gx, m->joy_gy)));
        float over = fmaxf(1, hypotf(x, y) / limit);
        m->joy_px = x / over;
        m->joy_py = y / over;
    }
    t->down = true;
    t->x = clampf(m->joy_cx + m->joy_dx + m->joy_px * r / p->screen_w, 0, 1);
    t->y = clampf(m->joy_cy + m->joy_dy + m->joy_py * r / p->screen_h, 0, 1);
}

// 換手後的起點：往移動方向的反側偏，讓下一段行程接近整個區域，而不是半個
static void look_start(const mapper_t *m, float x0, float y0, float w, float h, float *x, float *y)
{
    float ux = m->look_vx, uy = m->look_vy, len = sqrtf(ux * ux + uy * uy);
    if (len > 0) { ux /= len; uy /= len; }
    *x = x0 + w * (.5f - LOOK_BIAS * ux);
    *y = y0 + h * (.5f - LOOK_BIAS * uy);
}

static void step_look(mapper_t *m, const profile_t *p, int32_t dx, int32_t dy, uint32_t now)
{
    touch_t *t = &m->touch[m->look_slot];
    if (!p->look_w || !p->look_h) { t->down = false; return; }
    float x0 = frac(p->look_x) * p->screen_w, y0 = frac(p->look_y) * p->screen_h;
    float w = frac(p->look_w) * p->screen_w, h = frac(p->look_h) * p->screen_h;
    bool relay_mode = p->look_mode == LOOK_RELAY, steady = p->look_mode == LOOK_STEADY;
    float mx = dx * (p->sens_x / 256.0f), my = dy * (p->sens_y / 256.0f);

    m->carry_x += mx;
    m->carry_y += my;
    m->look_vx += (mx - m->look_vx) * .02f;
    m->look_vy += (my - m->look_vy) * .02f;
    m->look_fx += (mx - m->look_fx) * .12f;
    m->look_fy += (my - m->look_fy) * .12f;
    if (dx || dy) m->look_last_ms = now;

    if (m->look_lifting) {                                // 抬起期間的位移先累積，不丟
        if (now - m->look_lift_ms < (steady ? STEADY_MS : LOOK_LIFT_MS)) return;
        m->look_lifting = false;
        m->look_rejoin = true;
    }
    // 舊指下一步會撞牆時提前交接，避免停在邊界等滿固定重疊時間。
    uint32_t overlap = now - m->relay_ms;
    float tx = m->look_px + m->carry_x, ty = m->look_py + m->carry_y;
    bool blocked = tx < x0 || tx > x0 + w || ty < y0 || ty > y0 + h;
    if (m->relay && overlap >= m->relay_min && (blocked || overlap >= m->relay_hold)) {
        t->down = false;
        m->look_slot = m->look_slot == 1 ? 2 : 1;
        t = &m->touch[m->look_slot];
        m->look_px = t->x * p->screen_w;
        m->look_py = t->y * p->screen_h;
        m->relay = false;
        m->relay_ms = now;
        m->catchup_steps = m->catchup_window; // 新指已按下，可在舊指抬起時繼續移動
    }
    if (!t->down) {
        if (m->carry_x == 0 && m->carry_y == 0) { m->look_rejoin = false; return; }
        m->look_px = x0 + w / 2;
        m->look_py = y0 + h / 2;
        if (m->look_rejoin) look_start(m, x0, y0, w, h, &m->look_px, &m->look_py);
        m->look_rejoin = false;
        m->catchup_steps = m->catchup_window;
        m->look_press_ms = now;
        t->down = true;                                   // 先按下，停一下才移動
    } else if (now - m->look_press_ms < (steady ? STEADY_MS : LOOK_SETTLE_MS)) {
        return;                                           // 讓遊戲先看到按下的位置，位移繼續累積
    } else if (!m->relay && now - m->look_last_ms > LOOK_IDLE_MS && m->carry_x == 0 && m->carry_y == 0) {
        t->down = false;
        return;
    } else {
        float pending_x = 0, pending_y = 0;
        if (m->catchup_steps) {
            float keep = (m->catchup_steps - 1) / (float)m->catchup_steps;
            pending_x = (m->carry_x - mx) * keep;
            pending_y = (m->carry_y - my) * keep;
            m->catchup_steps--;
        }
        float nx = m->look_px + (m->carry_x - pending_x);
        float ny = m->look_py + (m->carry_y - pending_y);
        float cx = clampf(nx, x0, x0 + w), cy = clampf(ny, y0, y0 + h);
        // 超出區域的部分留到換手後再走；限制上限，避免極端靈敏度下停不下來
        m->carry_x = clampf(pending_x + (nx - cx), -w, w);
        m->carry_y = clampf(pending_y + (ny - cy), -h, h);
        if (m->relay && m->relay_follow && now - m->relay_ms >= LOOK_SETTLE_MS) {   // 新指同步移動
            touch_t *o = &m->touch[m->look_slot == 1 ? 2 : 1];
            // 第一次跟動補上新指按住不動那幾 ms 舊指走過的距離（遊戲若改跟新指，這段才不會丟）
            float ax = m->relay_moving ? m->look_px : m->relay_ax, ay = m->relay_moving ? m->look_py : m->relay_ay;
            m->relay_moving = true;
            o->x = clampf((o->x * p->screen_w + cx - ax) / p->screen_w, x0 / p->screen_w, (x0 + w) / p->screen_w);
            o->y = clampf((o->y * p->screen_h + cy - ay) / p->screen_h, y0 / p->screen_h, (y0 + h) / p->screen_h);
        }
        m->look_px = cx;
        m->look_py = cy;
        if (!relay_mode) {
            if (nx != cx || ny != cy) {
                // 這一步仍按住並送出邊界位置，下一步再抬起
                m->look_lifting = true;
                m->look_lift_ms = now;
            }
        } else if (!m->relay && now - m->relay_ms >= m->relay_min) {
            // 甩得越快越早開始，最多提前 40%
            float gx = clampf(fmaxf(fabsf(m->look_vx), fabsf(m->look_fx)) * m->relay_long * 1.2f, w * RELAY_MARGIN, w * .4f);
            float gy = clampf(fmaxf(fabsf(m->look_vy), fabsf(m->look_fy)) * m->relay_long * 1.2f, h * RELAY_MARGIN, h * .4f);
            if (nx != cx || ny != cy || (m->look_vx > 0 && cx > x0 + w - gx) || (m->look_vx < 0 && cx < x0 + gx) ||
                (m->look_vy > 0 && cy > y0 + h - gy) || (m->look_vy < 0 && cy < y0 + gy)) {
                float sx, sy;
                look_start(m, x0, y0, w, h, &sx, &sy);
                m->touch[m->look_slot == 1 ? 2 : 1] = (touch_t){true, clampf(sx / p->screen_w, 0, 1), clampf(sy / p->screen_h, 0, 1)};
                m->relay = true;
                m->relay_ms = now;
                m->relay_hold = random_ms(m, m->relay_short, m->relay_long);
                m->relay_moving = false;
                m->relay_ax = cx;
                m->relay_ay = cy;
            }
        }
    }
    t->x = clampf(m->look_px / p->screen_w, 0, 1);
    t->y = clampf(m->look_py / p->screen_h, 0, 1);
}

// 按住超過 MENU_HOLD_MS 的多功能鍵；沒有則回傳 -1
static int held_menu(const mapper_t *m, const profile_t *p, uint32_t now)
{
    for (int i = 0; i < p->node_count; i++)
        if (p->nodes[i].type == NODE_MENU && m->node[i].slot >= 0 && now - m->node[i].start_ms >= MENU_HOLD_MS) return i;
    return -1;
}

// 鼠標拖動多功能鍵的手指，不超出設定的圓
static void step_menu(mapper_t *m, const profile_t *p, int i, int32_t dx, int32_t dy)
{
    const profile_node_t *n = &p->nodes[i];
    float s = n->y2 / 256.0f, r = frac(n->x2) * p->screen_h;
    float x = m->node[i].mx + dx * s, y = m->node[i].my + dy * s, len = hypotf(x, y);
    if (len > r && len > 0) { x *= r / len; y *= r / len; }
    m->node[i].mx = x;
    m->node[i].my = y;
}

static int alloc_slot(const mapper_t *m, const profile_t *p)
{
    const int limit = m->slot_limit && m->slot_limit < MAPPER_SLOTS ? m->slot_limit : MAPPER_SLOTS;
    for (int s = FIRST_TAP_SLOT + (p->look_mode == LOOK_RELAY); s < limit; s++) {
        bool used = m->touch[s].down;
        for (int i = 0; i < PROFILE_MAX_NODES && !used; i++) used = m->node[i].slot == s;
        if (!used) return s;
    }
    return -1;
}

// 按鍵的手指按下。每次按下都在 radius 內重新取一個落點。沒有空的手指時回傳 false。
static bool press_node(mapper_t *m, const profile_t *p, int i, uint32_t now)
{
    const profile_node_t *n = &p->nodes[i];
    int s = alloc_slot(m, p);
    if (s < 0) return false;
    m->node[i].slot = (int8_t)s;
    m->node[i].start_ms = now;
    m->node[i].latched = true;
    m->node[i].mx = m->node[i].my = 0;
    // 遊戲會因為這個鍵停止奔跑（蹲、趴、開鏡）：跟著回到走路，下一次按 Shift 就是重新奔跑。
    // 放在真的按下手指的地方：長按才生效的鍵提早放開、手指用完沒按到，都不會誤取消
    if (n->flags & NF_STOP_RUN) m->sprint_latched = false;
    float x = frac(n->x), y = frac(n->y), dx, dy;
    if (n->type == NODE_BAG) {                          // 背包：打開、關閉輪流點兩個位置
        uint64_t bit = (uint64_t)1 << i;
        bool closing = m->bag_open & bit;
        if (closing) { x = frac(n->x2); y = frac(n->y2); }
        m->bag_open ^= bit;
        // 打開背包同時叫出遊戲游標（從設定的位置出現），關閉時一起收起；下一步 mapper_step 生效
        m->cursor_on = !closing;
        if (!closing) m->cursor_fresh = true;
    }
    float x2 = n->type == NODE_SWIPE ? frac(n->x2) : x;
    float y2 = n->type == NODE_SWIPE ? frac(n->y2) : y;
    contact_offset(m, p, n->radius ? n->radius : PROFILE_RADIUS_DEFAULT, &dx, &dy);
    // 滑動鍵整段平移，起終點均留在畫面內。
    m->node[i].dx = clampf(dx, -fminf(x, x2), 1 - fmaxf(x, x2));
    m->node[i].dy = clampf(dy, -fminf(y, y2), 1 - fmaxf(y, y2));
    m->touch[s] = (touch_t){true, x + m->node[i].dx, y + m->node[i].dy};
    return true;
}

static void lift_node(mapper_t *m, int i)
{
    if (m->node[i].slot >= 0) m->touch[m->node[i].slot].down = false;
    m->node[i].slot = -1;
}

enum { PH_IDLE, PH_WAIT, PH_DOWN, PH_GAP };

// 連點時每一下按住多久：約半個週期，但至少 MIN_TAP_MS，抬起至少 TAP_GAP_MS
static uint32_t repeat_period(const profile_node_t *n) { return n->repeat_ms > REPEAT_MIN_MS ? n->repeat_ms : REPEAT_MIN_MS; }
static uint32_t repeat_down(const profile_node_t *n)
{
    uint32_t t = repeat_period(n), d = t / 2;
    if (d > t - TAP_GAP_MS) d = t - TAP_GAP_MS;
    return d < MIN_TAP_MS ? MIN_TAP_MS : d;
}

// 有觸發旗標的按住鍵：
//   NF_TAP_RELEASE  按住時不動作，放開後點一下（按住 MIN_TAP_MS）
//   NF_HOLD_FIRST   按住 hold_ms 後才開始，之前放開就什麼都不做
//   NF_TAP_PRESS    開始時先點一下，隔 TAP_GAP_MS 再按住到放開
//   NF_REPEAT       開始後每 repeat_ms 點一下（最短 REPEAT_MIN_MS），放開就停
// 點擊中途放開，仍按滿 MIN_TAP_MS 才抬起，遊戲才看得到
static void step_flagged(mapper_t *m, const profile_t *p, int i, bool held, uint32_t now)
{
    const profile_node_t *n = &p->nodes[i];
    uint8_t f = n->flags;
    bool edge = held && !m->node[i].pressed, released = !held && m->node[i].pressed;
    m->node[i].pressed = held;
    uint32_t age = now - m->node[i].start_ms;

    if (f & NF_TAP_RELEASE) {
        if (m->node[i].slot >= 0) { if (age >= MIN_TAP_MS) lift_node(m, i); }
        else if (released) press_node(m, p, i, now);
        return;
    }
    if (edge && m->node[i].phase == PH_IDLE) {
        m->node[i].phase = PH_WAIT;
        m->node[i].key_ms = now;
        m->node[i].taps = 0;
    }
    switch (m->node[i].phase) {
    case PH_WAIT:
        if (!held) m->node[i].phase = PH_IDLE;
        else if ((!(f & NF_HOLD_FIRST) || now - m->node[i].key_ms >= n->hold_ms) && press_node(m, p, i, now))
            m->node[i].phase = PH_DOWN;
        break;
    case PH_DOWN: {
        bool tapping = (f & NF_REPEAT) || ((f & NF_TAP_PRESS) && !m->node[i].taps);
        uint32_t hold = f & NF_REPEAT ? repeat_down(n) : MIN_TAP_MS;
        if (!held || tapping) {
            if (age < (held ? hold : MIN_TAP_MS)) break;
            lift_node(m, i);
            m->node[i].taps++;
            m->node[i].gap_ms = now;
            m->node[i].phase = held ? PH_GAP : PH_IDLE;
        }
        break;
    }
    case PH_GAP: {
        uint32_t gap = f & NF_REPEAT ? repeat_period(n) - repeat_down(n) : TAP_GAP_MS;
        if (!held) m->node[i].phase = PH_IDLE;
        else if (now - m->node[i].gap_ms >= gap && press_node(m, p, i, now)) m->node[i].phase = PH_DOWN;
        break;
    }
    }
}

static void step_nodes(mapper_t *m, const profile_t *p, const kmlink_state_t *in, int32_t wheel, uint32_t now)
{
    // 先處理抬起，讓槽位可以馬上被新按鍵使用
    for (int pass = 0; pass < 2; pass++) {
        for (int i = 0; i < p->node_count; i++) {
            const profile_node_t *n = &p->nodes[i];
            bool is_wheel = n->code == CODE_WHEEL_UP || n->code == CODE_WHEEL_DOWN;
            bool down = is_wheel ? (n->code == CODE_WHEEL_UP ? wheel > 0 : wheel < 0) : mapper_code_down(in, n->code);
            int8_t *slot = &m->node[i].slot;
            uint32_t age = now - m->node[i].start_ms;
            bool flagged = n->type == NODE_HOLD && (n->flags & NF_MASK) && !is_wheel;

            if (pass == 0) {
                if (*slot < 0 || flagged) continue;
                touch_t *t = &m->touch[*slot];
                bool release;
                if (n->type == NODE_SWIPE) {
                    float k = clampf(age / (float)SWIPE_MS, 0, 1);
                    t->x = frac(n->x) + (frac(n->x2) - frac(n->x)) * k + m->node[i].dx;
                    t->y = frac(n->y) + (frac(n->y2) - frac(n->y)) * k + m->node[i].dy;
                    release = age > SWIPE_MS + 10;
                } else if (n->type == NODE_MENU) {
                    t->x = clampf(frac(n->x) + m->node[i].dx + m->node[i].mx / p->screen_w, 0, 1);
                    t->y = clampf(frac(n->y) + m->node[i].dy + m->node[i].my / p->screen_h, 0, 1);
                    release = !down && age >= MIN_TAP_MS;
                } else if (n->type == NODE_BAG) {
                    release = age >= MIN_TAP_MS;                      // 點一下就放，按住按鍵也不會一直按著
                } else if (n->type == NODE_TOGGLE && !is_wheel) {
                    if (down && !m->node[i].pressed) m->node[i].latched = false;
                    release = !m->node[i].latched && age >= MIN_TAP_MS;
                } else {
                    release = !down && age >= MIN_TAP_MS;
                }
                if (release) {
                    t->down = false;
                    *slot = -1;
                    if (n->type == NODE_TOGGLE) m->node[i].pressed = down;   // 這次按下已用於鬆開
                }
                continue;
            }

            if (flagged) { step_flagged(m, p, i, down, now); continue; }
            if (n->type == NODE_BAG && (n->flags & NF_BAG_HOLD)) {
                // 按住模式：背包開著與否跟著按鍵走，不一致就點一下（按下點「開」、放開點「關」）。
                // 上一下還沒點完（手指還按著）就等下一圈，手指用完也下一圈再試
                if (down != ((m->bag_open >> i) & 1) && *slot < 0) press_node(m, p, i, now);
                m->node[i].pressed = down;
                continue;
            }
            // 手指用完時不記成已按下，下一圈再試，空出來就補按（否則要放開重按才有反應）
            if (down && !m->node[i].pressed && *slot < 0 && !press_node(m, p, i, now)) continue;
            m->node[i].pressed = down;
        }
    }
}

void mapper_step(mapper_t *m, const profile_t *p, const kmlink_state_t *in, uint32_t now)
{
    if (!m->has_base || m->session != in->session) {       // S3-A 重啟過，重新取位移基準
        m->has_base = true;
        m->session = in->session;
        m->base_x = in->x; m->base_y = in->y; m->base_wheel = in->wheel;
    }
    int32_t dx = (int16_t)(in->x - m->base_x), dy = (int16_t)(in->y - m->base_y);
    int32_t wheel = (int16_t)(in->wheel - m->base_wheel);
    m->base_x = in->x; m->base_y = in->y; m->base_wheel = in->wheel;

    // 切換鍵按一下顯示游標，再按一下隱藏（cursor_hold：按住顯示、放開隱藏）；懸浮窗不在時不顯示。游標期間左鍵只控制游標觸點。
    // 懸浮窗心跳短暫中斷（cursor_enabled 暫時為 false）只先藏起來，恢復後在原位置重新出現；真的關掉由呼叫端清 cursor_on。
    bool toggle = mapper_code_down(in, p->toggle_code);
    if (p->cursor_hold) {
        if (toggle != m->toggle_prev && m->game_mode) {
            if (toggle) m->cursor_fresh = true;               // 每次按下都從設定的位置出現
            m->cursor_on = toggle;
        }
    } else if (toggle && !m->toggle_prev && m->game_mode && m->cursor_enabled) m->cursor_fresh = m->cursor_on = !m->cursor_on;
    m->toggle_prev = toggle;
    if (!m->game_mode) m->cursor_on = false;
    kmlink_state_t filtered = *in;
    bool cursor = m->cursor_on && m->cursor_enabled;
    bool left = (in->buttons & 1) != 0;
    if (!left) m->suppress_left = false;
    if (cursor != m->cursor_active) {
        m->cursor_active = cursor;
        m->suppress_left = left && (!cursor || m->left_prev);
        bool was_down = m->touch[1].down || (p->look_mode == LOOK_RELAY && m->touch[2].down);
        if (cursor && m->cursor_fresh) {                  // 按切換鍵叫出來時從設定的位置出現
            m->cursor_fresh = false;
            m->cursor_x = frac(p->cursor_x);
            m->cursor_y = frac(p->cursor_y);
        }
        if (cursor) {
            // 解除已按住或鎖定的左鍵，其他鍵位與搖桿繼續運作。
            for (int i = 0; i < p->node_count; ++i) {
                if (p->nodes[i].code != CODE_MOUSE_LEFT) continue;
                int slot = m->node[i].slot;
                if (slot >= 0) m->touch[slot].down = false;
                m->node[i].slot = -1;
                m->node[i].pressed = m->node[i].latched = false;
                m->node[i].phase = PH_IDLE;
            }
        }
        m->touch[1].down = false;
        if (p->look_mode == LOOK_RELAY) m->touch[2].down = false;
        reset_look(m);
        // 同一觸點 ID 重用前，讓手機有時間收到抬起。
        m->cursor_change_ms = now;
        m->cursor_gap = was_down;
    }
    m->left_prev = left;
    if (m->cursor_gap && now - m->cursor_change_ms >= 4) m->cursor_gap = false;
    if (cursor || m->suppress_left) filtered.buttons &= ~1;
    if (m->game_mode) in = &filtered;

    if (!m->game_mode) {
        m->mouse_dx += dx; m->mouse_dy += dy; m->mouse_wheel += wheel;
        m->mouse_buttons = in->buttons;
        return;
    }
    m->mouse_dx = m->mouse_dy = m->mouse_wheel = 0;
    m->mouse_buttons = 0;

    if (m->look_lifting) m->touch[1].down = false;         // 上一步已送出邊界位置
    step_joystick(m, p, in, now);
    int menu = m->cursor_active ? -1 : held_menu(m, p, now);
    if ((menu >= 0) != m->menu_active) {                 // 多功能鍵長按：視角手指先抬起，鼠標改拖選單
        m->menu_active = menu >= 0;
        if (m->menu_active) {
            m->touch[m->look_slot].down = false;
            if (m->relay) m->touch[m->look_slot == 1 ? 2 : 1].down = false;
            reset_look(m);
        }
    }
    if (m->cursor_active && m->cursor_system) {
        m->mouse_dx = dx;
        m->mouse_dy = dy;
        m->mouse_buttons = !m->cursor_gap && left && !m->suppress_left ? 1 : 0;
    } else if (m->cursor_active) {
        float cs = p->cursor_sens ? p->cursor_sens / 256.f : 1;    // 游標靈敏度
        m->cursor_x = clampf(m->cursor_x + dx * cs / p->screen_w, 0, 1);
        m->cursor_y = clampf(m->cursor_y + dy * cs / p->screen_h, 0, 1);
        touch_t *t = &m->touch[1];
        if (!m->cursor_gap && left && !m->suppress_left) {
            if (!t->down) {
                m->cursor_press_ms = now;
                contact_offset(m, p, CURSOR_OFFSET_PX, &m->cursor_dx, &m->cursor_dy);
            }
            *t = (touch_t){true, clampf(m->cursor_x + m->cursor_dx, 0, 1), clampf(m->cursor_y + m->cursor_dy, 0, 1)};
        } else if (now - m->cursor_press_ms >= MIN_TAP_MS) {
            t->down = false;
        }
    } else if (menu >= 0) {
        step_menu(m, p, menu, dx, dy);
    } else if (!m->cursor_gap) {
        step_look(m, p, dx, dy, now);
    } else {
        m->carry_x += dx * (p->sens_x / 256.0f);
        m->carry_y += dy * (p->sens_y / 256.0f);
        if (dx || dy) m->look_last_ms = now;
    }
    step_nodes(m, p, in, wheel, now);
}
