// 先開哪個鍵鼠介面。S3 只有 8 個 USB 通道，開錯了真正的鼠標就沒有位子。
// 很多電競鍵盤自帶一個「鼠標介面」（鼠標也常自帶鍵盤介面），從不送資料。以前一報到就開，並且當成鼠標已經接上：
// 真正的鼠標如果不是標準 Boot 介面就不會再去開，通道不夠時也是它被擠掉，而且狀態還顯示正常（2026-12-17）。
// 純函式，tests/test_host.c 在電腦上測。
#pragma once
#include <stdbool.h>
#include <stdint.h>

typedef struct {
    uint8_t addr;
    bool used;          // 這一格有東西
    bool boot;          // 標準的 Boot 鍵盤或鼠標介面
    bool first;         // 這個設備的第一個標準介面。是什麼設備，看第一個最準
    bool seen;          // 真的送過資料
    bool kbd, mouse;    // 哪一種（等著開的非標準介面還不知道，都是 false）
    bool real_kbd, real_mouse;   // 確定是真的：設備的主介面，或者送過資料
} iface_info_t;

// 等著開的 w[i] 排第幾，越小越先；-1 = 不用開了。o 是已經開著的
//   0 設備的主介面（標準鍵盤、鼠標）  1 整個設備都沒有標準介面，要看報告描述符
//   2 同一個設備的第二個標準介面（接收器的鼠標，或鍵盤自帶的假鼠標）  3 已有可用介面的設備的其他介面，還缺才看
int iface_rank(const iface_info_t *w, int n, int i, const iface_info_t *o, int m);

// 只計算同一 USB 位址已開的類別。另一件的 Boot 可能不送資料，不能據此略過本機的非 Boot。
void iface_have(const iface_info_t *w, const iface_info_t *o, int m, bool *kbd, bool *mouse);

// 通道不夠、w 打不開時，關掉哪一個開著的介面讓位；-1 = 沒有能關的。送過資料的一定不關
//   主介面要位子：關掉任何一個附帶的
//   附帶介面要位子，而且那一種還沒有真的：別的設備的鍵盤已經用過，就關掉同一個設備沒用過的鍵盤（有線鍵盤＋無線接收器的鼠標）
int iface_victim(const iface_info_t *w, int rank, const iface_info_t *o, int m);

// 主介面不設限。第二件設備還沒開啟時，附帶介面須保留 EP0 和主介面各一條。
// 已有兩個不同設備都只報同一類時，容許補缺少的類別，但仍留一條給下一個 EP0。
unsigned iface_reserve(const iface_info_t *w, int rank, const iface_info_t *o, int m, bool pressure);

// 下游正在枚舉或剛失敗，先歸還一個從沒用過的附帶介面。主介面不作盲目讓位。
int iface_spare(const iface_info_t *o, int m, unsigned used, bool pressure);
