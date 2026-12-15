// 燒錄：從網頁燒錄器的固件庫下載固件，經 COM 口寫進 ESP32-S3（和 APP 的 EspRom.java 同一套 ROM 協議）。
//
// 板子經 COM 口（CH343）接電腦：DTR／RTS 走開發板的自動下載電路進 ROM 下載模式，換到 460800 寫入（失敗退回 115200）。
// 已經在下載模式的 USB-Serial-JTAG（303A:1001，按住 BOOT 插 USB 口）也能燒。
// Windows 沒有內建 zlib，用不壓縮的 FLASH_BEGIN／FLASH_DATA；固件本身只能壓到七成，差別不大。
#include "app.h"
#include "net.h"

namespace {

const std::wstring BASE = RELEASE_PATH;

// ================================================================ 小工具

std::wstring kb(long long n)
{
    wchar_t b[32];
    if (n >= 1 << 20) swprintf(b, 32, L"%.1f MB", n / 1048576.0);
    else swprintf(b, 32, L"%lld KB", n / 1024);
    return b;
}

uint32_t u32(const uint8_t *b) { return b[0] | b[1] << 8 | b[2] << 16 | (uint32_t)b[3] << 24; }
void put32(std::vector<uint8_t> &v, uint32_t x) { for (int i = 0; i < 4; i++) v.push_back((uint8_t)(x >> (8 * i))); }

// ================================================================ 串口

struct Serial {
    HANDLE h = INVALID_HANDLE_VALUE;
    bool dtr = false;
    int timeout = -1;
    ~Serial() { if (h != INVALID_HANDLE_VALUE) CloseHandle(h); }
    void open(const std::wstring &name) {
        h = CreateFileW((L"\\\\.\\" + name).c_str(), GENERIC_READ | GENERIC_WRITE, 0, nullptr, OPEN_EXISTING, 0, nullptr);
        if (h == INVALID_HANDLE_VALUE) fail(name + L" 打不開（被別的程式占用？）");
        EscapeCommFunction(h, CLRRTS);
        EscapeCommFunction(h, CLRDTR);
        SetupComm(h, 16384, 16384);
        baud(115200);
        PurgeComm(h, PURGE_RXCLEAR | PURGE_TXCLEAR);
    }
    void baud(DWORD rate) {
        DCB d = {sizeof d};
        GetCommState(h, &d);
        d.BaudRate = rate;
        d.ByteSize = 8;
        d.Parity = NOPARITY;
        d.StopBits = ONESTOPBIT;
        d.fBinary = TRUE;
        d.fParity = d.fOutxCtsFlow = d.fOutxDsrFlow = d.fOutX = d.fInX = d.fDsrSensitivity = d.fAbortOnError = FALSE;
        d.fDtrControl = dtr ? DTR_CONTROL_ENABLE : DTR_CONTROL_DISABLE;
        d.fRtsControl = RTS_CONTROL_DISABLE;
        if (!SetCommState(h, &d)) fail(L"設定串口失敗");
    }
    void set_dtr(bool v) { dtr = v; EscapeCommFunction(h, v ? SETDTR : CLRDTR); }
    // usbser.sys 只在 DTR 變化時才送出控制線狀態：改 RTS 後再設一次 DTR（esptool 的做法）
    void set_rts(bool v) { EscapeCommFunction(h, v ? SETRTS : CLRRTS); EscapeCommFunction(h, dtr ? SETDTR : CLRDTR); }
    void write(const std::vector<uint8_t> &b) {
        DWORD w = 0;
        if (!WriteFile(h, b.data(), (DWORD)b.size(), &w, nullptr) || w != b.size()) fail(L"串口寫入失敗（線被拔掉？）");
    }
    int read(uint8_t *b, int max, int ms) {
        if (ms < 1) ms = 1;
        if (ms != timeout) {                    // 有資料就立刻回來，沒有就最多等 ms
            COMMTIMEOUTS t = {MAXDWORD, MAXDWORD, (DWORD)ms, 0, 1000};
            SetCommTimeouts(h, &t);
            timeout = ms;
        }
        DWORD n = 0;
        if (!ReadFile(h, b, max, &n, nullptr)) fail(L"串口讀取失敗（線被拔掉？）");
        return (int)n;
    }
};

// ================================================================ ROM 協議（esptool 的 ROM 路徑）

enum { OP_FLASH_BEGIN = 0x02, OP_FLASH_DATA = 0x03, OP_SYNC = 0x08, OP_WRITE_REG = 0x09, OP_READ_REG = 0x0A, OP_SPI_PARAMS = 0x0B,
       OP_SPI_ATTACH = 0x0D, OP_CHANGE_BAUD = 0x0F, OP_MD5 = 0x13, OP_SECURITY = 0x14 };
const int BLOCK = 0x400;
const uint32_t RTC = 0x60008000, WDT_CONFIG0 = RTC + 0x98, WDT_CONFIG1 = RTC + 0x9C, WDT_PROTECT = RTC + 0xB0, SWD_CONF = RTC + 0xB4,
               SWD_PROTECT = RTC + 0xB8, OPTION1 = 0x6000812C, MAC_EFUSE = 0x60007044, WDT_KEY = 0x50D83AA1, SWD_KEY = 0x8F1D312A;

struct Rom {
    Serial &port;
    uint8_t rx[4096];
    int rx_len = 0, rx_pos = 0;
    std::vector<uint8_t> frame;
    bool in_frame = false, esc = false;
    explicit Rom(Serial &s) : port(s) {}

    void send(int op, const std::vector<uint8_t> &data, uint32_t chk) {
        std::vector<uint8_t> raw = {0, (uint8_t)op, (uint8_t)data.size(), (uint8_t)(data.size() >> 8)};
        put32(raw, chk);
        raw.insert(raw.end(), data.begin(), data.end());
        std::vector<uint8_t> o = {0xC0};
        for (uint8_t x : raw) {
            if (x == 0xC0) { o.push_back(0xDB); o.push_back(0xDC); }
            else if (x == 0xDB) { o.push_back(0xDB); o.push_back(0xDD); }
            else o.push_back(x);
        }
        o.push_back(0xC0);
        port.write(o);
    }
    bool read_frame(DWORD deadline, std::vector<uint8_t> &out) {
        for (;;) {
            while (rx_pos < rx_len) {
                uint8_t b = rx[rx_pos++];
                if (!in_frame) { if (b == 0xC0) { in_frame = true; frame.clear(); } continue; }
                if (esc) { esc = false; frame.push_back(b == 0xDC ? 0xC0 : b == 0xDD ? 0xDB : b); }
                else if (b == 0xDB) esc = true;
                else if (b == 0xC0) { if (frame.empty()) continue; in_frame = false; out = frame; return true; }
                else frame.push_back(b);
            }
            int left = (int)(deadline - GetTickCount());
            if (left <= 0) return false;
            rx_len = port.read(rx, sizeof rx, left < 100 ? left : 100);
            rx_pos = 0;
        }
    }
    void flush() { rx_len = rx_pos = 0; in_frame = esc = false; while (port.read(rx, sizeof rx, 20) > 0) {} }
    // 回傳 [val(4) + 資料]
    bool command(int op, const std::vector<uint8_t> &data, uint32_t chk, int ms, std::vector<uint8_t> &r) {
        send(op, data, chk);
        DWORD deadline = GetTickCount() + ms;
        std::vector<uint8_t> p;
        while (read_frame(deadline, p)) {
            if (p.size() < 8 || p[0] != 1 || p[1] != op) continue;
            r.assign(p.begin() + 4, p.end());
            return true;
        }
        return false;
    }
    std::vector<uint8_t> check(int op, const std::vector<uint8_t> &data, uint32_t chk, int resp, int ms) {
        std::vector<uint8_t> r;
        wchar_t m[96];
        if (!command(op, data, chk, ms, r)) { swprintf(m, 96, L"板子沒有回應（命令 0x%02X）", op); fail(m); }
        size_t s = 4 + resp;
        if (r.size() < s + 2) { swprintf(m, 96, L"回覆太短（命令 0x%02X）", op); fail(m); }
        if (r[s]) { swprintf(m, 96, L"板子回報錯誤 0x%02X（命令 0x%02X）", r[s + 1], op); fail(m); }
        return r;
    }
    static std::vector<uint8_t> pack(std::initializer_list<uint32_t> v) { std::vector<uint8_t> b; for (uint32_t x : v) put32(b, x); return b; }

    bool sync(int tries) {
        std::vector<uint8_t> d = {7, 7, 0x12, 0x20};
        d.resize(36, 0x55);
        flush();
        std::vector<uint8_t> r, p;
        for (int i = 0; i < tries; i++) {
            if (command(OP_SYNC, d, 0, 120, r)) {
                DWORD end = GetTickCount() + 120;
                while (read_frame(end, p)) {}
                return true;
            }
        }
        return false;
    }
    // esptool 的 ClassicReset：EN 拉低，再在 IO0 拉低時放開 EN
    void reset_into_bootloader() {
        port.set_dtr(false);
        port.set_rts(true);
        Sleep(100);
        port.set_dtr(true);
        port.set_rts(false);
        Sleep(50);
        port.set_dtr(false);
    }
    uint32_t read_reg(uint32_t a) { return u32(check(OP_READ_REG, pack({a}), 0, 0, 3000).data()); }
    void write_reg(uint32_t a, uint32_t v, uint32_t mask = 0xFFFFFFFF) { check(OP_WRITE_REG, pack({a, v, mask, 0}), 0, 0, 3000); }
    int chip() {
        std::vector<uint8_t> r;
        if (!command(OP_SECURITY, {}, 0, 3000, r) || r.size() < 4 + 20 + 2 || r[24]) return -1;
        return (int)u32(&r[16]);
    }
    std::wstring mac() {
        uint32_t m0 = read_reg(MAC_EFUSE), m1 = read_reg(MAC_EFUSE + 4);
        wchar_t b[24];
        swprintf(b, 24, L"%02x:%02x:%02x:%02x:%02x:%02x", (m1 >> 8) & 255, m1 & 255, m0 >> 24, (m0 >> 16) & 255, (m0 >> 8) & 255, m0 & 255);
        return b;
    }
    void disable_watchdogs() {
        write_reg(WDT_PROTECT, WDT_KEY);
        write_reg(WDT_CONFIG0, 0);
        write_reg(WDT_PROTECT, 0);
        write_reg(SWD_PROTECT, SWD_KEY);
        write_reg(SWD_CONF, read_reg(SWD_CONF) | 0x80000000);
        write_reg(SWD_PROTECT, 0);
    }
    // 換鮑率：ROM 回覆後兩邊一起換，再讀一個暫存器確認
    bool change_baud(DWORD rate) {
        std::vector<uint8_t> r;
        if (!command(OP_CHANGE_BAUD, pack({rate, 0}), 0, 3000, r)) return false;
        port.baud(rate);
        Sleep(60);
        flush();
        try { read_reg(MAC_EFUSE); return true; } catch (Fail &) { return false; }
    }
    void attach() {
        check(OP_SPI_ATTACH, std::vector<uint8_t>(8, 0), 0, 0, 3000);
        check(OP_SPI_PARAMS, pack({0, 16u << 20, 64 * 1024, 4096, 256, 0xFFFF}), 0, 0, 3000);
    }
    std::string flash_md5(uint32_t off, uint32_t size) {
        int ms = (int)(8000LL * size / (1 << 20)) + 5000;
        std::vector<uint8_t> r = check(OP_MD5, pack({off, size, 0, 0}), 0, 32, ms);
        std::string s(r.begin() + 4, r.begin() + 36);
        for (char &c : s) c = (char)tolower((unsigned char)c);
        return s;
    }
    void watchdog_reset() {
        try {
            write_reg(OPTION1, 0, 1);
            write_reg(WDT_PROTECT, WDT_KEY);
            write_reg(WDT_CONFIG1, 2000);
            write_reg(WDT_CONFIG0, (1u << 31) | (5u << 28) | (1u << 8) | 2);
            write_reg(WDT_PROTECT, 0);
        } catch (Fail &) {}
    }
    void rts_reset() { port.set_dtr(false); port.set_rts(true); Sleep(120); port.set_rts(false); }
};

struct Region { uint32_t offset; std::vector<uint8_t> data; };

// 要寫的段：keep = true 時跳過分區表裡的資料分區（NVS、phy_init：鍵位和設定）
std::vector<Region> regions(const std::vector<uint8_t> &img, uint32_t offset, bool keep)
{
    std::vector<std::pair<uint32_t, uint32_t>> skip;
    if (keep && offset == 0 && img.size() > 0x9000)
        for (uint32_t at = 0x8000; at + 32 <= 0x8C00; at += 32) {
            if (img[at] != 0xAA || img[at + 1] != 0x50) break;
            if (img[at + 2] == 1) skip.push_back({u32(&img[at + 4]), u32(&img[at + 4]) + u32(&img[at + 8])});
        }
    std::sort(skip.begin(), skip.end());
    std::vector<Region> out;
    uint32_t pos = 0, n = (uint32_t)img.size();
    for (auto &s : skip) {
        uint32_t a = std::max(pos, std::min(s.first, n)), b = std::min(s.second, n);
        if (a > pos) out.push_back({offset + pos, std::vector<uint8_t>(img.begin() + pos, img.begin() + a)});
        pos = std::max(pos, b);
    }
    if (pos < n) out.push_back({offset + pos, std::vector<uint8_t>(img.begin() + pos, img.end())});
    return out;
}

int app_offset(const std::vector<uint8_t> &img)
{
    for (uint32_t at = 0x8000; at + 32 <= 0x8C00 && at + 32 <= img.size(); at += 32) {
        if (img[at] != 0xAA || img[at + 1] != 0x50) break;
        if (img[at + 2] == 0) return (int)u32(&img[at + 4]);
    }
    return -1;
}

// ================================================================ 狀態

CRITICAL_SECTION cs;
bool cs_ready;
flash::State st;
std::vector<flash::Firmware> list;
std::wstring list_err;
bool list_loading;
HWND notify;
const float WEIGHT[6] = {.10f, .05f, .12f, .63f, .08f, .02f};

void lock() { if (!cs_ready) { InitializeCriticalSection(&cs); cs_ready = true; } EnterCriticalSection(&cs); }
void unlock() { LeaveCriticalSection(&cs); }
DWORD last_post;

void post(bool force)
{
    DWORD now = GetTickCount();
    if (!force && now - last_post < 33) return;
    last_post = now;
    if (notify) PostMessageW(notify, WM_FLASH, 0, 0);
}

void set(int step, float f, const std::wstring *title, const std::wstring *detail)
{
    lock();
    st.step = step;
    st.fraction = f;
    st.indeterminate = false;
    if (title) st.title = *title;
    if (detail) st.detail = *detail;
    unlock();
    post(true);
}
void set(int step, float f, const std::wstring &title, const std::wstring &detail) { set(step, f, &title, &detail); }

void progress(float f, const std::wstring *detail = nullptr)
{
    lock();
    st.fraction = f;
    if (detail) st.detail = *detail;
    unlock();
    post(false);
}

std::vector<uint8_t> fetch(const flash::Firmware &fw)
{
    std::wstring file = cache_dir() + L"\\fw-" + wide(fw.sha256) + L".bin";
    HANDLE h = CreateFileW(file.c_str(), GENERIC_READ, FILE_SHARE_READ, nullptr, OPEN_EXISTING, 0, nullptr);
    if (h != INVALID_HANDLE_VALUE) {
        std::vector<uint8_t> d(GetFileSize(h, nullptr));
        DWORD n = 0;
        ReadFile(h, d.data(), (DWORD)d.size(), &n, nullptr);
        CloseHandle(h);
        if (n == d.size() && sha256(d) == fw.sha256) { progress(1); return d; }
    }
    std::vector<uint8_t> d = http_get(BASE + wide(fw.path), [](long long done, long long total) {
        std::wstring t = kb(done) + (total > 0 ? L" / " + kb(total) : L"");
        progress(total > 0 ? (float)done / total : 0, &t);
    }, fw.size);
    if (fw.size && (int)d.size() != fw.size) fail(L"下載的檔案大小不對，請再試一次");
    if (sha256(d) != fw.sha256) fail(L"下載的檔案校驗不符，請再試一次");
    h = CreateFileW(file.c_str(), GENERIC_WRITE, 0, nullptr, CREATE_ALWAYS, 0, nullptr);
    if (h != INVALID_HANDLE_VALUE) { DWORD n; WriteFile(h, d.data(), (DWORD)d.size(), &n, nullptr); CloseHandle(h); }
    return d;
}

struct Job { flash::Firmware fw; bool target_b; int mode; std::wstring port; bool rom_port; };

void finish(int state, const std::wstring &title, const std::wstring &detail)
{
    lock();
    st.state = state;
    if (state == flash::DONE) { st.step = flash::STEPS - 1; st.fraction = 1; }
    st.indeterminate = false;
    st.title = title;
    st.detail = detail;
    unlock();
    post(true);
}

void run(Job job)
{
    const flash::Firmware &fw = job.fw;
    bool native = job.rom_port;
    try {
        std::vector<uint8_t> img = fetch(fw);
        if (fw.offset == 0 && (img.size() < 16 || img[0] != 0xE9 || img[12] != 9)) fail(L"這個固件不是給 ESP32-S3 的");

        set(1, 0, L"正在連接板子", L"讓出 " + job.port);
        io::pause(true);
        Serial port;
        port.open(job.port);
        Rom rom(port);
        std::wstring note = native ? L"USB 下載模式" : L"正在進入下載模式";
        progress(.2f, &note);
        bool synced = false;
        if (native) synced = rom.sync(20);
        else for (int i = 0; i < 4 && !synced; i++) { rom.reset_into_bootloader(); Sleep(150); synced = rom.sync(6); }
        if (!synced) fail(native ? L"板子沒有回應。拔掉重插後再試一次"
                                 : L"板子沒有進入下載模式。按住板子的 BOOT 鍵、按一下 RST，放開 BOOT 後再試一次");
        int chip = rom.chip();
        if (chip >= 0 && chip != 9) fail(L"這塊板子不是 ESP32-S3");
        std::wstring mac = rom.mac(), speed = L"115200";
        if (!native) {                                  // 換快一點；不行就重來一次留在 115200
            if (rom.change_baud(460800)) speed = L"460800";
            else {
                port.baud(115200);
                rom.reset_into_bootloader();
                Sleep(150);
                if (!rom.sync(6)) fail(L"換鮑率後板子沒有回應，請再試一次");
            }
        } else {
            rom.disable_watchdogs();
        }
        rom.attach();
        note = L"檢查板上的韌體";
        progress(.85f, &note);
        int app = fw.offset == 0 ? app_offset(img) : -1;
        auto board_is = [&](const char *project) {
            uint8_t want[32] = {};
            memcpy(want, project, strlen(project));
            return rom.flash_md5(app + 0x50, 32) == md5(want, 32);
        };
        if (job.mode != flash::FULL && app > 0 && board_is(job.target_b ? "input_side" : "touch_side")) {
            if (native) rom.watchdog_reset(); else rom.rts_reset();
            const wchar_t *got = job.target_b ? L"S3-A" : L"S3-B", *want = job.target_b ? L"S3-B" : L"S3-A";
            fail(std::wstring(L"接著的板子上是 ") + got + L" 的韌體，和選的「" + want + L"」不同，板子沒有被改動。選錯的話請改選；確定要把這塊改成 " + want + L"，方式選「全量」再燒一次。");
        }
        // 第一次還是更新：分區表一樣、專案名稱一樣 → 板上已有這套韌體
        bool layout = app > 0 && img.size() >= (size_t)app + 0x70 && u32(&img[app + 0x20]) == 0xABCD5432;
        bool ours = layout && rom.flash_md5(0x8000, 0x1000) == md5(&img[0x8000], 0x1000) && rom.flash_md5(app + 0x50, 32) == md5(&img[app + 0x50], 32);
        bool full = job.mode == flash::FULL || !ours;
        std::wstring why;
        std::vector<Region> todo;
        if (full) {
            todo = regions(img, fw.offset, false);
            why = job.mode == flash::FULL ? L"全量寫入，鍵位和設定會清空" : !layout ? L"看不懂這個固件的分區，全量寫入"
                : job.mode == flash::UPDATE ? L"板上不是這套韌體（或分區不同），改用全量寫入" : L"第一次燒這套韌體，全量寫入";
        } else {
            for (Region &r : regions(img, fw.offset, true))
                if (rom.flash_md5(r.offset, (uint32_t)r.data.size()) != md5(r.data.data(), r.data.size())) todo.push_back(std::move(r));
            if (todo.empty()) {
                set(5, 0, L"正在重新開機", L"板上已經是這個版本");
                if (native) rom.watchdog_reset(); else rom.rts_reset();
                io::pause(false);
                finish(flash::DONE, L"已經是最新版本", L"板上已經是 " + fw.version + L"，沒有改動");
                return;
            }
            why = L"板上已有這套韌體，只更新有變動的部分，鍵位和設定保留";
        }
        progress(1, &why);
        std::wstring how = full ? L"（全量）" : L"（更新）";
        long long total = 0, done = 0;
        for (Region &r : todo) total += r.data.size();
        for (Region &r : todo) {
            uint32_t blocks = (uint32_t)((r.data.size() + BLOCK - 1) / BLOCK);
            set(2, 0, L"正在擦除" + how, why);
            lock(); st.indeterminate = true; unlock();
            post(true);
            int erase_ms = (int)(40000LL * r.data.size() / (1 << 20)) + 5000;
            rom.check(OP_FLASH_BEGIN, Rom::pack({(uint32_t)r.data.size(), blocks, BLOCK, r.offset, 0}), 0, 0, erase_ms);
            set(3, total ? (float)done / total : 0, L"正在寫入" + how, kb(done) + L" / " + kb(total) + L" · " + speed);
            for (uint32_t i = 0; i < blocks; i++) {
                size_t from = (size_t)i * BLOCK, n = std::min((size_t)BLOCK, r.data.size() - from);
                std::vector<uint8_t> d = Rom::pack({BLOCK, i, 0, 0});
                d.insert(d.end(), r.data.begin() + from, r.data.begin() + from + n);
                d.resize(16 + BLOCK, 0xFF);             // 最後一塊補 0xFF
                uint32_t chk = 0xEF;
                for (size_t k = 16; k < d.size(); k++) chk ^= d[k];
                for (int attempt = 0;; attempt++) {
                    try { rom.check(OP_FLASH_DATA, d, chk, 0, 8000); break; }
                    catch (Fail &) { if (attempt >= 2) throw; }
                }
                done += n;
                std::wstring t = kb(done) + L" / " + kb(total) + L" · " + speed;
                progress((float)done / total, &t);
            }
        }
        set(4, 0, L"正在校驗", L"核對板上內容和固件一致");
        for (size_t i = 0; i < todo.size(); i++) {
            Region &r = todo[i];
            if (rom.flash_md5(r.offset, (uint32_t)r.data.size()) != md5(r.data.data(), r.data.size())) {
                wchar_t m[96];
                swprintf(m, 96, L"校驗不符：0x%X 開始的 %u KB 寫入後內容不對，請再燒一次", r.offset, (unsigned)(r.data.size() / 1024));
                fail(m);
            }
            progress((i + 1.f) / todo.size());
        }
        set(5, 0, L"正在重新開機", L"");
        if (native) rom.watchdog_reset(); else rom.rts_reset();
        io::pause(false);
        note = full ? (job.mode != flash::FULL && !ours ? L"第一次燒錄，全量寫入" : L"全量寫入，鍵位和設定已清空")
                                 : L"只更新了程式（" + kb(total) + L"），鍵位和設定保留";
        finish(flash::DONE, L"燒錄完成", fw.version + L" · " + note + L" · " + mac);
    } catch (Fail &f) {
        io::pause(false);
        finish(flash::FAILED, L"燒錄沒有完成", f.msg);
    } catch (std::exception &e) {
        io::pause(false);
        finish(flash::FAILED, L"燒錄沒有完成", wide(e.what()));
    }
}

} // namespace

// ================================================================ 對外

const wchar_t *flash::STEP_NAMES[flash::STEPS] = {L"下載", L"連接", L"擦除", L"寫入", L"校驗", L"重開"};

void flash::load_list(HWND n, bool force)
{
    lock();
    notify = n;
    bool skip = list_loading || (!list.empty() && !force);
    if (!skip) { list_loading = true; list_err.clear(); }
    unlock();
    if (skip) return;
    HANDLE t = CreateThread(nullptr, 0, [](void *) -> DWORD {
        std::vector<Firmware> out;
        std::wstring err;
        try {
            Json m = parse_json(http_get(BASE + L"manifest.json", nullptr, 0));
            for (const Json &f : m["firmwares"].a)
                for (const Json &b : f["builds"].a) {
                    if (b["chipFamily"].s != "ESP32-S3" || b["parts"].a.size() != 1) continue;
                    const Json &part = b["parts"].a[0];
                    Firmware x;
                    x.id = f["id"].s;
                    x.name = wide(f["name"].s);
                    x.version = wide(f["version"].s);
                    x.path = part["path"].s;
                    x.sha256 = part["sha256"].s;
                    for (char &c : x.sha256) c = (char)tolower((unsigned char)c);
                    x.size = (int)part["size"].n;
                    const Json &off = part["offset"];
                    x.offset = off.t == Json::NUM ? (int)off.n : (int)strtol(off.s.empty() ? "0" : off.s.c_str(), nullptr, 0);
                    x.board_b = x.id.rfind("esp32-b", 0) == 0;
                    bool dup = x.path.empty() || (x.id.rfind("esp32-a", 0) != 0 && !x.board_b);
                    for (const Firmware &y : out) dup |= y.sha256 == x.sha256;
                    if (!dup) out.push_back(x);
                }
            if (out.empty()) err = L"伺服器上沒有可用的固件";
        } catch (Fail &f) {
            err = f.msg;
        }
        lock();
        list = out;
        list_err = err;
        list_loading = false;
        unlock();
        post(true);
        return 0;
    }, nullptr, 0, nullptr);
    if (t) CloseHandle(t);
}

bool flash::loading() { lock(); bool b = list_loading; unlock(); return b; }
std::wstring flash::list_error() { lock(); std::wstring e = list_err; unlock(); return e; }

bool flash::firmware(bool b, Firmware *out)
{
    lock();
    bool found = false;
    for (const Firmware &f : list) if (f.board_b == b) { *out = f; found = true; break; }
    unlock();
    return found;
}

void flash::start(HWND n, const Firmware &fw, bool target_b, int mode, const std::wstring &port, bool rom_port)
{
    lock();
    if (st.state == RUNNING) { unlock(); return; }
    notify = n;
    st = State();
    st.state = RUNNING;
    st.title = L"正在下載韌體";
    st.detail = fw.name + L" · " + fw.version;
    unlock();
    post(true);
    Job *job = new Job{fw, target_b, mode, port, rom_port};
    HANDLE t = CreateThread(nullptr, 0, [](void *p) -> DWORD {
        Job *j = (Job *)p;
        run(*j);
        delete j;
        return 0;
    }, job, 0, nullptr);
    if (t) CloseHandle(t);
}

flash::State flash::state() { lock(); State s = st; unlock(); return s; }

float flash::overall(const State &s)
{
    if (s.state == DONE) return 1;
    float t = 0;
    for (int i = 0; i < s.step && i < STEPS; i++) t += WEIGHT[i];
    return t + WEIGHT[std::min(s.step, STEPS - 1)] * std::max(0.f, std::min(1.f, s.fraction));
}

void flash::reset()
{
    lock();
    if (st.state != RUNNING) st = State();
    unlock();
    post(true);
}
