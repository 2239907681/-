// 程式更新：從自己的伺服器讀簽過名的清單 update.signed（格式見 tools/app_release.py、tools/update_sign.py），
// 比現在新就下載新的 exe，核對大小和 SHA-256 後換掉自己再重新打開。
//
//   "windows": {"code": 10301, "version": "1.3.1", "min": 10301, "rollout": 100, "path": "windows/….exe", "size": …, "sha256": "…", "notes": "…"}
//
// - 現在的版本比 min 舊 = 一定要更新（main.cpp 用更新頁取代整個畫面）。
// - rollout：只推給百分之幾的電腦。每台自己抽一個 0..99 的數字記著，不上傳；一定要更新的和自己按檢查的不受影響。
// - seq 每次發佈加一，比看過的舊就不理，別人不能拿以前的清單來擋更新。
// - 驗過的清單原樣存起來，每次打開都重新驗；之後斷網也還記得。從來沒讀到過清單（一直沒有網路）就照常能用。
// - 換成新版後舊程式先不走，等新版真的跑起來；新版打不開就換回舊版，而且不再強制那一版。
// - 下載失敗時讓人改用夸克網盤。
#include "net.h"

namespace {

const std::wstring BASE = RELEASE_PATH;
// 清單的簽名公鑰：平常用的、備用的。私鑰在發佈的電腦上。換掉就收不到以後的更新
#define KEYS {"942133989569d3679aacac5ad0496d36b607872e0f17c065df32956421b4ee286bf2a9d41c9e89dddd850972c9dbab79e4be1c8b97e117c3f0dfb2c507d893a4", \
              "d6965eeb3983fdc3a934f0787d5fc6a9fe11b391706d83dc8011a6acaaebf5c288b70ecababd1f5739575004afbee51156a3657e17dab8d744cd0716cdf9535e"}
SRWLOCK mu = SRWLOCK_INIT;
struct Guard { Guard() { AcquireSRWLockExclusive(&mu); } ~Guard() { ReleaseSRWLockExclusive(&mu); } };

HWND notify;
update::State st;
std::string path, sha;
long long size_;
int code, min_code, fw_latest, rollout = 100;
double seq;                         // 看過最新的清單是第幾份
int bucket;                         // 這台電腦抽到的 0..99，見 rollout
int bad;                            // 在這台電腦打不開的版本
bool asked;                         // 自己按了檢查更新：不看 rollout
std::string quark, quark_code;
HANDLE ev_left, ev_ok, child;       // 換成新版時和新程式打招呼用，見 relaunch、watch
bool running;                       // 檢查或下載的執行緒在跑
ULONGLONG checked_at;
bool check_ok;
bool swapped;                       // 檔案已經換成新版，只差重新打開

std::wstring exe_path()
{
    wchar_t p[MAX_PATH * 2] = {};
    GetModuleFileNameW(nullptr, p, MAX_PATH * 2 - 1);
    return p;
}

void post() { if (notify) PostMessageW(notify, WM_UPDATE, 0, 0); }

bool write_file(const std::wstring &file, const std::vector<uint8_t> &d)
{
    HANDLE h = CreateFileW(file.c_str(), GENERIC_WRITE, 0, nullptr, CREATE_ALWAYS, FILE_ATTRIBUTE_NORMAL, nullptr);
    if (h == INVALID_HANDLE_VALUE) return false;
    DWORD n = 0;
    bool ok = WriteFile(h, d.data(), (DWORD)d.size(), &n, nullptr) && n == d.size();
    CloseHandle(h);
    if (!ok) DeleteFileW(file.c_str());
    return ok;
}

std::vector<uint8_t> read_file(const std::wstring &file)
{
    std::vector<uint8_t> d;
    HANDLE h = CreateFileW(file.c_str(), GENERIC_READ, FILE_SHARE_READ, nullptr, OPEN_EXISTING, 0, nullptr);
    if (h == INVALID_HANDLE_VALUE) return d;
    DWORD n = GetFileSize(h, nullptr), got = 0;
    if (n && n < 1 << 20) {
        d.resize(n);
        if (!ReadFile(h, d.data(), n, &got, nullptr)) got = 0;
        d.resize(got);
    }
    CloseHandle(h);
    return d;
}

int read_number(const wchar_t *name, int none)
{
    std::vector<uint8_t> d = read_file(cache_dir() + name);
    return d.empty() ? none : atoi(std::string(d.begin(), d.end()).c_str());
}

void write_number(const wchar_t *name, int v)
{
    std::string s = std::to_string(v);
    write_file(cache_dir() + name, std::vector<uint8_t>(s.begin(), s.end()));
}

void judge()                        // 呼叫前要先拿到 mu
{
    bool newer = code > APP_BUILD && !path.empty();
    st.forced = newer && APP_BUILD < min_code && code != bad;
    st.available = newer && (st.forced || asked || (bucket < rollout && code != bad));
}

bool apply(const std::vector<uint8_t> &raw)      // 回傳簽名對不對、看不看得懂、是不是比看過的新
{
    std::vector<uint8_t> body = open_signed(raw, KEYS);
    if (body.empty()) { trace("更新清單的簽名不對，不理它"); return false; }
    const Json m = parse_json(body), &w = m["windows"];
    if (w.t != Json::OBJ) return false;
    Guard g;
    if (m["seq"].n < seq) { trace("更新清單是舊的，不理它"); return false; }
    seq = m["seq"].n;
    rollout = w["rollout"].t == Json::NUM ? (int)w["rollout"].n : 100;
    quark = m["quarkWin"].s.compare(0, 21, "https://pan.quark.cn/") ? "" : m["quarkWin"].s;      // quark 是 APP 的資料夾
    quark_code = m["quarkWinCode"].s;
    fw_latest = (int)m["firmware"]["b"]["build"].n;     // 固件庫裡最新的 S3-B 固件
    code = (int)w["code"].n;
    min_code = (int)w["min"].n;
    path = w["path"].s;
    sha = w["sha256"].s;
    for (char &c : sha) c = (char)tolower((unsigned char)c);
    size_ = (long long)w["size"].n;
    st.version = wide(w["version"].s);
    st.notes = wide(w["notes"].s);
    st.quark = !quark.empty();
    judge();
    return true;
}

DWORD WINAPI check_thread(void *)
{
    bool ok = false;
    try {
        std::vector<uint8_t> raw = http_get(BASE + L"update.signed", nullptr, 0);
        ok = apply(raw);
        if (ok) write_file(cache_dir() + L"\\update.signed", raw);
    } catch (Fail &f) {
        trace("檢查更新失敗：%ls", f.msg.c_str());
    }
    {
        Guard g;
        running = false;
        check_ok = ok;
        st.checking = false;
        st.check_failed = !ok;
    }
    post();
    return 0;
}

void finish(int state, const std::wstring &error)
{
    { Guard g; running = false; st.state = state; st.error = error; }
    if (!error.empty()) trace("更新失敗：%ls", error.c_str());
    post();
}

DWORD WINAPI download_thread(void *)
{
    std::wstring url;
    std::string want;
    long long size;
    { Guard g; url = BASE + wide(path); want = sha; size = size_; }
    try {
        DWORD last = 0;
        std::vector<uint8_t> d = http_get(url, [&](long long n, long long total) {
            DWORD t = GetTickCount();
            if (t - last < 50) return;
            last = t;
            { Guard g; st.fraction = total > 0 ? (float)n / total : 0; }
            post();
        }, size);
        if ((long long)d.size() != size || sha256(d) != want || d.size() < 2 || d[0] != 'M' || d[1] != 'Z') fail(L"下載的檔案校驗不符，請再試一次");
        // 執行中的 exe 不能覆寫，但可以改名：自己改成 .old，新的放到原本的檔名
        std::wstring exe = exe_path(), fresh = exe + L".new", old = exe + L".old";
        if (!write_file(fresh, d)) fail(L"程式所在的資料夾不能寫入。請把程式移到桌面再打開，或用瀏覽器下載");
        if (!MoveFileExW(exe.c_str(), old.c_str(), MOVEFILE_REPLACE_EXISTING)) {
            DeleteFileW(fresh.c_str());
            fail(L"換不掉舊的程式檔（可能被防毒軟體擋住），請用瀏覽器下載");
        }
        if (!MoveFileExW(fresh.c_str(), exe.c_str(), 0)) {
            MoveFileExW(old.c_str(), exe.c_str(), 0);
            DeleteFileW(fresh.c_str());
            fail(L"換不掉舊的程式檔（可能被防毒軟體擋住），請用瀏覽器下載");
        }
        trace("已換成新版，準備重新打開");
        { Guard g; swapped = true; }
        finish(update::RESTART, L"");
    } catch (Fail &f) {
        finish(update::FAILED, f.msg);
    }
    return 0;
}

void spawn(LPTHREAD_START_ROUTINE fn)
{
    HANDLE t = CreateThread(nullptr, 0, fn, nullptr, 0, nullptr);
    if (t) CloseHandle(t);
    else { Guard g; running = false; st.checking = false; }
}

} // namespace

static std::wstring greet(const wchar_t *what, DWORD pid) { return std::wstring(L"CHYKeymapperPC-") + what + L"-" + std::to_wstring(pid); }
static bool old_left;               // 還有換下來的舊程式檔沒刪
static ULONGLONG born;

bool update::after_restart(const wchar_t *cmd)
{
    born = GetTickCount64();
    old_left = true;
    const wchar_t *p = wcsstr(cmd, L"--updated ");
    if (p) {                                        // 等舊的程式放開視窗和 COM 口，才不會被當成重複開啟
        DWORD pid = wcstoul(p + 10, nullptr, 10);
        ev_ok = OpenEventW(EVENT_MODIFY_STATE, FALSE, greet(L"ok", pid).c_str());
        HANDLE h[2] = {OpenProcess(SYNCHRONIZE, FALSE, pid), OpenEventW(SYNCHRONIZE, FALSE, greet(L"left", pid).c_str())};
        if (h[0]) WaitForMultipleObjects(h[1] ? 2 : 1, h, FALSE, 10000);
        for (HANDLE x : h) if (x) CloseHandle(x);
    }
    return !p && wcsstr(cmd, L"--failed");
}

void update::start(HWND h)
{
    notify = h;
    DeleteFileW((cache_dir() + L"\\update.json").c_str());     // 1.3.0 留下的，沒有簽名
    LARGE_INTEGER t;
    QueryPerformanceCounter(&t);
    bucket = read_number(L"\\bucket.txt", -1);
    if (bucket < 0 || bucket > 99) write_number(L"\\bucket.txt", bucket = (int)((t.QuadPart ^ GetCurrentProcessId() * 7919ull) % 100));
    bad = read_number(L"\\bad.txt", 0);
    std::vector<uint8_t> raw = read_file(cache_dir() + L"\\update.signed");
    if (!raw.empty()) apply(raw);
    check();
}

void update::check(bool now)
{
    {
        Guard g;
        if (now) { asked = true; judge(); }
        if (running || st.state == RESTART) return;
        running = st.checking = true;
        checked_at = GetTickCount64();
    }
    post();
    spawn(check_thread);
}

void update::tick()
{
    if (GetTickCount64() - born > 2000) {           // 視窗開著、畫過幾次畫面了：新版沒問題，叫舊的程式可以走了
        if (ev_ok) { SetEvent(ev_ok); CloseHandle(ev_ok); ev_ok = nullptr; }
        if (old_left) {
            std::wstring old = exe_path() + L".old";
            old_left = GetFileAttributesW(old.c_str()) != INVALID_FILE_ATTRIBUTES && !DeleteFileW(old.c_str());
        }
    }
    ULONGLONG wait;
    { Guard g; wait = check_ok ? 6 * 3600 * 1000ull : 60 * 1000ull; if (running || GetTickCount64() - checked_at < wait) return; }
    check();
}

void update::download()
{
    bool again;
    {
        Guard g;
        if (running || !st.available || st.state == RESTART) return;
        again = swapped;
        running = !again;
        st.state = again ? RESTART : LOADING;
        st.fraction = 0;
        st.error.clear();
    }
    post();
    if (again) return;
    spawn(download_thread);
}

bool update::relaunch()
{
    DWORD me = GetCurrentProcessId();
    if (!ev_left) ev_left = CreateEventW(nullptr, TRUE, FALSE, greet(L"left", me).c_str());
    if (!ev_ok) ev_ok = CreateEventW(nullptr, TRUE, FALSE, greet(L"ok", me).c_str());
    std::wstring exe = exe_path(), cmd = L"\"" + exe + L"\" --updated " + std::to_wstring(me);
    STARTUPINFOW si = {sizeof si};
    PROCESS_INFORMATION pi = {};
    if (!CreateProcessW(exe.c_str(), &cmd[0], nullptr, nullptr, FALSE, 0, nullptr, nullptr, &si, &pi)) {
        trace("新版打不開：%lu", GetLastError());
        revert();
        finish(FAILED, L"新版在這台電腦打不開，已經換回原本的版本，可以照常使用");
        return false;
    }
    CloseHandle(pi.hThread);
    child = pi.hProcess;
    return true;
}

// 把換下來的舊程式檔換回來，記住這一版在這台電腦不能用（不再強制，自己按更新還是可以再試）
void update::revert()
{
    std::wstring exe = exe_path(), old = exe + L".old", broken = exe + L".bad";
    bool ok = MoveFileExW(exe.c_str(), broken.c_str(), MOVEFILE_REPLACE_EXISTING) && MoveFileExW(old.c_str(), exe.c_str(), 0);
    if (!ok) MoveFileExW(broken.c_str(), exe.c_str(), 0);
    else DeleteFileW(broken.c_str());
    trace("換回舊版%s", ok ? "" : "失敗");
    Guard g;
    if (ok) { swapped = false; write_number(L"\\bad.txt", bad = code); judge(); }
}

void update::watch()
{
    if (!child) return;
    SetEvent(ev_left);
    HANDLE h[2] = {ev_ok, child};
    DWORD r = WaitForMultipleObjects(2, h, FALSE, 120000);
    if (r != WAIT_OBJECT_0 + 1) return;              // 跑起來了；或是過了兩分鐘還開著，不動它
    trace("新版一打開就關掉了");
    revert();
    std::wstring exe = exe_path(), cmd = L"\"" + exe + L"\" --failed";
    STARTUPINFOW si = {sizeof si};
    PROCESS_INFORMATION pi = {};
    if (CreateProcessW(exe.c_str(), &cmd[0], nullptr, nullptr, FALSE, 0, nullptr, nullptr, &si, &pi)) { CloseHandle(pi.hThread); CloseHandle(pi.hProcess); }
}

int update::want_fw() { Guard g; return std::max(NEED_FW, fw_latest); }
update::State update::state() { Guard g; return st; }
std::wstring update::url() { Guard g; return quark.empty() ? std::wstring(RELEASE_URL) + wide(path) : wide(quark); }
std::wstring update::url_code() { Guard g; return quark.empty() ? L"" : wide(quark_code); }
