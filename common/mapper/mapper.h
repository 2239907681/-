// 鍵鼠 -> 觸點。算法參考 QtScrcpyCore 的 inputconvertgame（Apache-2.0）：
// 搖桿漸進推出、視角到邊界後抬起並回到中心、停止移動一段時間後抬起。純 C，可在電腦上測試。
#pragma once
#include "kmlink.h"
#include "profile.h"
#include "hand.h"

#define MAPPER_SLOTS 8             // 0 搖桿，1 視角，2..7 按鍵（雙指接力時 2 也給視角）

typedef struct { bool down; float x, y; } touch_t;      // 遊戲方向比例 0..1

typedef struct {
    touch_t touch[MAPPER_SLOTS];
    bool game_mode;                // false = 不輸出觸控（沒有鍵位、編輯中）；位移和滾輪累積在 mouse_*，由呼叫端取用後清零
    int32_t mouse_dx, mouse_dy, mouse_wheel;
    uint8_t mouse_buttons;

    bool cursor_enabled;           // 懸浮窗在線，才能顯示游標
    bool cursor_on;                // 切換鍵按出來的游標（懸浮窗短暫失聯時保留，恢復後再顯示）
    bool cursor_fresh;             // 下次出現時回到設定的位置（只有按切換鍵叫出來時）
    bool cursor_active, suppress_left, cursor_gap, left_prev, menu_active;
    float cursor_x, cursor_y, cursor_dx, cursor_dy;
    uint32_t cursor_change_ms, cursor_press_ms;

    // 以下為內部狀態
    bool has_base, toggle_prev;
    // 背包鍵目前是不是打開的（每個節點一位）。mapper_release 不清：鍵鼠短暫斷線後下一下仍是關閉；換鍵位時呼叫端清零
    uint64_t bag_open;
    bool sprint_latched, shift_prev;   // 切換奔跑：按一下 Shift 鎖定奔跑，再按一下才取消
    uint8_t session;
    uint16_t base_x, base_y, base_wheel;
    uint32_t offset_seed;
    uint8_t slot_limit;            // 按鍵最多用到第幾槽（不含），預設 MAPPER_SLOTS；iOS 觸控板 7 指、留一格墊底，設成 6
    // 雙指接力的交接時間（毫秒）：新指按下後至少等 relay_min 才放開舊指，平常重疊 relay_short..relay_long（隨機）。
    // 預設照 Android 調；iOS 的觸控經縮放轉換，新指的按下晚一點才到遊戲，要重疊久一點
    uint8_t relay_min, relay_short, relay_long;
    // 接力重疊期間新指也跟著動（按下停 LOOK_SETTLE_MS 後和舊指同步位移）：遊戲若改跟最新按下的手指，
    // 重疊期間轉動也不會停。2026-12-10 iOS 實測接力本身沒有空檔，但新指要原地停 38–46 ms，推測是黏手的原因
    bool relay_follow;
    // 視角手指按下（起步、換手）後，累積的位移分幾步補完（每步約 1 ms）。預設 12；iOS 用 3（2026-12-10 實測起步較跟手）
    uint8_t catchup_window;
    bool relay_moving;                     // relay_follow：新指已經開始跟動
    float relay_ax, relay_ay;              // relay_follow：接力開始時舊指的位置（新指第一次跟動時補上舊指這段走過的距離）
    // 游標用手機系統的指標（iOS：AssistiveTouch 的圓形指標）：游標期間不出觸點，
    // 鼠標位移和左鍵改放進 mouse_dx/dy、mouse_buttons，由呼叫端當普通滑鼠送出
    bool cursor_system;
    // 輪盤手勢模型（APP 採樣頁錄的）；NULL 或沒有推出軌跡時照舊用內建的弧線和微動。換模型後要呼叫 mapper_release
    const hand_t *hand;
    int8_t joy_ta, joy_tb;                 // 這段移動混合的兩條軌跡，-1 = 這段不用模型
    float joy_tw, joy_tside;               // 混合比例、側向的正負
    float joy_reach;                       // 這次推出的距離（輪盤半徑為 1；照手勢模型可能推到圈外），轉向時保持
    float joy_hx, joy_hy;                  // 按住時停的位置（微動繞著它）
    bool joy_arc;                          // 這段沿圓弧走（轉向）：角度和半徑一起內插，不切過輪盤裡面
    bool joy_sprint;                       // 目前的目標是奔跑鈕：放開時要先拉回中心，避免遊戲鎖定自動奔跑
    float joy_px, joy_py, joy_dx, joy_dy;
    float joy_cx, joy_cy;                  // 這次按下的輪盤中心（比例）；有隨機框時每次按下重新取
    float joy_tx, joy_ty, joy_fx, joy_fy, joy_gx, joy_gy, joy_bow;   // 目標方向、本段移動的起點、終點和弧度
    uint32_t joy_seg_ms, joy_seg_len, joy_push_end;
    float look_px, look_py, carry_x, carry_y;
    float look_vx, look_vy;                // 近期移動方向（約 50ms 平均）
    float look_fx, look_fy;                // 反應較快的速度（約 8ms），用來算接力提前量
    uint32_t look_last_ms, look_lift_ms, look_press_ms, relay_ms;
    uint8_t relay_hold;             // 這次接力要重疊多久（ms），每次隨機
    bool look_lifting, look_rejoin, relay;
    uint8_t catchup_steps;                 // 剩餘幾步補完換手期間累積的位移
    uint8_t look_slot;                     // 目前負責視角的手指
    // mx/my：多功能鍵被鼠標拖動的距離（像素）。phase/key_ms/gap_ms：有觸發旗標的按鍵（見 step_flagged）
    struct { bool pressed, latched; int8_t slot; uint8_t phase, taps; uint32_t start_ms, key_ms, gap_ms; float dx, dy, mx, my; } node[PROFILE_MAX_NODES];
} mapper_t;

void mapper_init(mapper_t *m);
// 鬆開全部手指（斷線、換設定、進入編輯時呼叫）。不改變遊戲/鼠標模式。
void mapper_release(mapper_t *m);
// 約每 1ms 呼叫一次
void mapper_step(mapper_t *m, const profile_t *p, const kmlink_state_t *in, uint32_t now_ms);

// 某個代碼目前是否按下（滾輪除外）
bool mapper_code_down(const kmlink_state_t *in, uint8_t code);
// 遊戲方向 -> 手機直屏方向（Android 觸控屏座標固定為直屏）
void mapper_to_panel(uint8_t rotation, float x, float y, float *px, float *py);

// 手機接外接顯示器（HDMI）鏡像時，Android 把 USB 觸控螢幕改對應到那台顯示器，畫面在裡面等比例置中、有黑邊。
// 遊戲畫面 (0..1) 先縮放位移到顯示器上的內容範圍，再依顯示器方向旋轉。沒接顯示器時是整面 (0, 0, 1, 1)。
typedef struct { uint8_t rotation; float x, y, w, h; } panel_map_t;
#define PANEL_MAP_LEN 9
// 內容：方向、x、y、w、h（各 int16 小端，1/16384）。不合法時回傳 false，*m 不變
bool panel_map_parse(const uint8_t *d, uint16_t len, panel_map_t *m);
void panel_map_apply(const panel_map_t *m, float x, float y, float *px, float *py);
