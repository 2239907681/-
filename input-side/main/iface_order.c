#include "iface_order.h"
#include "s3_hub.h"

int iface_rank(const iface_info_t *w, int n, int i, const iface_info_t *o, int m)
{
    bool opened_boot = false, same_kbd = false, same_mouse = false;
    // 首個 Boot 可能只是廠商介面。略過後改由下一個候選接手，否則剩下兩個以上
    // 會互相視為附帶介面，在通道已用到 6/8 時永遠輪不到真正的鍵鼠。
    int primary = -1;
    for (int k = 0; k < n; k++) {
        if (!w[k].used || !w[k].boot || w[k].addr != w[i].addr) continue;
        if (primary < 0 || w[k].first) primary = k;
        if (w[k].first) break;  // 拔插後較早報到的介面不一定在較前面的空格
    }
    for (int k = 0; k < m; k++) if (o[k].used) {
        if (o[k].addr != w[i].addr) continue;
        opened_boot |= o[k].boot;
        same_kbd |= o[k].kbd;
        same_mouse |= o[k].mouse;
    }
    if (w[i].boot) {
        // 同一設備已有打開的鍵盤（或鼠標）時，不再重複開第二個同類 Boot 介面（防附帶介面佔通道或搶切協議）
        if ((w[i].kbd && same_kbd) || (w[i].mouse && same_mouse)) return -1;
        return !opened_boot && primary == i ? 0 : 2;
    }
    if (primary < 0 && !opened_boot && !same_kbd && !same_mouse) return 1;
    // 不同接收器的第一個 Boot 都可能不送資料，不能用另一件的宣告擋住本機。
    // 本機兩種欄位俱全時，別為了讀廠商描述符關掉尚未按過的主介面。
    return same_kbd && same_mouse ? -1 : 3;
}

// 無線鼠標接收器的第一個 Boot 可能是鍵盤。獨立鍵盤也接上後，兩個主介面
// 如果正好用到 6/8，也不能一直等使用者按鍵，才讓接收器的附帶介面提供鼠標。
static bool completes_pair(const iface_info_t *candidate, const iface_info_t *o, int m)
{
    bool own = false, other = false, kbd = false, mouse = false;
    for (int k = 0; k < m; k++) {
        // 開啟前和考慮回收時都要看其餘介面。回收時 candidate 本身也在 o 裡。
        if (!o[k].used || &o[k] == candidate) continue;
        kbd |= o[k].kbd;
        mouse |= o[k].mouse;
        if (!o[k].real_kbd && !o[k].real_mouse) continue;
        if (o[k].addr == candidate->addr) own = true;
        else other = true;
    }
    if (!own || !other || kbd == mouse) return false;
    // 非 Boot 須開啟後才能看描述符。無用的介面由 open_one 隨即釋放。
    if (!candidate->boot && !candidate->kbd && !candidate->mouse) return true;
    return kbd ? candidate->mouse : candidate->kbd;
}

unsigned iface_reserve(const iface_info_t *w, int rank, const iface_info_t *o, int m, bool pressure)
{
    if (rank < 2) return S3_RESERVE_NONE;
    return !pressure && completes_pair(w, o, m) ? S3_RESERVE_EP0 : S3_RESERVE_PAIR;
}

int iface_spare(const iface_info_t *o, int m, unsigned used, bool pressure)
{
    if (!pressure || used <= S3_USB_CHANNELS - S3_RESERVE_PAIR) return -1;
    for (int k = 0; k < m; k++) {
        if (!o[k].used || o[k].seen || o[k].real_kbd || o[k].real_mouse) continue;
        // 另一口可能只在查狀態，未曾移動的鼠標一旦關閉就得重插。若新主介面
        // 確實拿不到通道，仍可在 open_waiting 透過 iface_victim 讓位。
        if (!completes_pair(&o[k], o, m)) return k;
    }
    return -1;
}

void iface_have(const iface_info_t *w, const iface_info_t *o, int m, bool *kbd, bool *mouse)
{
    *kbd = *mouse = false;
    for (int k = 0; k < m; k++) if (o[k].used && o[k].addr == w->addr) {
        *kbd |= o[k].kbd;
        *mouse |= o[k].mouse;
    }
}

int iface_victim(const iface_info_t *w, int rank, const iface_info_t *o, int m)
{
    bool kbd = false, mouse = false;
    for (int k = 0; k < m; k++) if (o[k].used) { kbd |= o[k].real_kbd; mouse |= o[k].real_mouse; }
    const bool need_mouse = !mouse && (w->mouse || !w->boot), need_kbd = !kbd && (w->kbd || !w->boot);
    for (int k = 0; k < m; k++) {
        if (!o[k].used || o[k].seen) continue;
        if (rank < 2) {
            if (!o[k].real_kbd && !o[k].real_mouse) return k;
            continue;
        }
        if (o[k].addr != w->addr) continue;
        for (int j = 0; j < m; j++) {
            if (!o[j].used || !o[j].seen || o[j].addr == w->addr) continue;
            if ((need_mouse && o[k].kbd && !o[k].mouse && o[j].kbd) || (need_kbd && o[k].mouse && !o[k].kbd && o[j].mouse)) return k;
        }
    }
    return -1;
}
