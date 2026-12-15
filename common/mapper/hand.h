// 輪盤手勢模型：使用者在 APP 採樣頁錄的推出、轉向軌跡，S3-B 每次推輪盤時從裡面挑兩條混合播放。
// 所有遊戲共用一份（是「你的手」，不是某個遊戲的設定），和鍵位分開存。
#pragma once
#include <stdbool.h>
#include <stddef.h>
#include <stdint.h>

#define HAND_POINTS     16     // 每條軌跡等時間間隔取 16 點（起點 (0,0) 不存）
#define HAND_MAX        32
#define HAND_HEADER     16
#define HAND_STROKE_LEN 35
#define HAND_MAX_LEN    (HAND_HEADER + HAND_MAX * HAND_STROKE_LEN)

enum { HAND_PUSH = 0, HAND_TURN = 1 };

// along：沿起點→終點方向走了多少（終點 = 1）；side：側向偏離（相對行程長度）。
// 推出的 side 以行程方向轉 +90°（畫面座標 y 朝下）為正；轉向的 side 以「遠離輪盤中心」為正。
typedef struct {
    uint8_t type;
    uint16_t ms;                   // 這條軌跡花的時間
    float dist;                    // 錄的時候的行程長度（輪盤半徑為 1）
    float along[HAND_POINTS], side[HAND_POINTS];
} hand_stroke_t;

typedef struct {
    uint32_t id;                   // APP 產生，用來確認板上的是不是同一份
    uint8_t n, n_push, n_turn;     // n = 0：沒有模型，輪盤照舊
    float drift_r;                 // 按住時手指自然漂移的半徑（輪盤半徑為 1），0 = 不動
    uint16_t drift_ms;             // 漂移一段的平均時間
    float push_scale, turn_scale;  // 播放時的時間倍率：APP 設定的推出／轉向時間 ÷ 錄到的中位數（1 = 照錄的速度）
    hand_stroke_t s[HAND_MAX];     // 推出在前、轉向在後
} hand_t;

// 格式：[0]'H' [1]'D' [2]版本 2 [3]條數 n [4..7]id [8..9]drift_r（萬分之一半徑） [10..11]drift_ms
//   [12..13]推出時間 ms [14..15]轉向時間 ms（播放時把錄到的中位數換成這個，保留每條之間的快慢差別；0 = 照錄的速度）
//   之後每條 35 byte：[0]類型 [1]時間（×4 ms） [2]行程（百分之一半徑） [3..18]along（÷200） [19..34]side（有號，÷400）
// 推出的行程 > 1 表示推到圈外（真人推輪盤常推出圈外），播放時照這個距離推。
// 不合法時回傳 false，out 不變。n = 0 表示清除模型。
bool hand_parse(const uint8_t *d, size_t len, hand_t *out);
