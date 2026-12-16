// 程式更新：从自己的伺服器读签过名的清单 update.signed（格式见 tools/app_release.py、tools/update_sign.py），
// 比现在新就下载新的 exe，核对大小和 SHA-256 后换掉自己再重新打开。
//
//   "windows": {"code": 10301, "version": "1.3.1", "min": 10301, "rollout": 100, "path": "windows/….exe", "size": …, "sha256": "…", "notes": "…"}
//
// - 现在的版本比 min 旧 = 一定要更新（main.cpp 用更新页取代整个画面）。
// - rollout：只推给百分之几的电脑。每台自己抽一个 0..99 的数字记著，不上传；一定要更新的和自己按检查的不受影响。
// - seq 每次发布加一，比看过的旧就不理，别人不能拿以前的清单来挡更新。
// - 验过的清单原样存起来，每次打开都重新验；之后断网也还记得。从来没读到过清单（一直没有网路）就照常能用。
// - 换成新版后旧程式先不走，等新版真的跑起来；新版打不开就换回旧版，而且不再强制那一版。
// - 下载失败时让人改用夸克网盘。
#include "net.h"

namespace {

const std::wstring BASE = RELEASE_PATH;
// 清单的签名公钥：平常用的、备用的。私钥在发布的电脑上。换掉就收不到以后的更新
#define KEYS {"942133989569d3679aacac5ad0496d36b607872e0f17c065df32956421b4ee286bf2a9d41c9e89dddd850972c9dbab79e4be1c8b97e117c3f0dfb2c507d893a4", \
              "d6965eeb3983fdc3a934f0787d5fc6a9fe11b391706d83dc8011a6acaaebf5c288b70ecababd1f5739575004afbee51156a3657e17dab8d744cd0716cdf9535e"}
SRWLOCK mu = SRWLOCK_INIT;
struct Guard { Guard() { AcquireSRWLockExclusive(&mu); } ~Guard() { ReleaseSRWLockExclusive(&mu); } };

HWND notify;
update::State st;
std::string path, sha;
long long size_;
int code, min_code, fw_latest, rollout = 100;
double seq;                         // 看过最新的清单是第几份
int bucket;                         // 这台电脑抽到的 0..99，见 rollout
int bad;                            // 在这台电脑打不开的版本
bool asked;                         // 自己按了检查更新：不看 rollout
std::string quark, quark_code;
HANDLE ev_left, ev_ok, child;       // 换成新版时和新程式打招呼用，见 relaunch、watch
bool running;                       // 检查或下载的执行绪在跑
ULONGLONG checked_at;
bool check_ok;
bool swapped;                       // 档案已经换成新版，只差重新打开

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

bool apply(const std::vector<uint8_t> &raw)      // 回传签名对不对、看不看得懂、是不是比看过的新
{
    std::vector<uint8_t> body = open_signed(raw, KEYS);
    if (body.empty()) { trace("更新清单的签名不对，不理它"); return false; }
    const Json m = parse_json(body), &w = m["windows"];
    if (w.t != Json::OBJ) return false;
    Guard g;
    if (m["seq"].n < seq) { trace("更新清单是旧的，不理它"); return false; }
    seq = m["seq"].n;
    rollout = w["rollout"].t == Json::NUM ? (int)w["rollout"].n : 100;
    quark = m["quarkWin"].s.compare(0, 21, "https://pan.quark.cn/") ? "" : m["quarkWin"].s;      // quark 是 APP 的资料夹
    quark_code = m["quarkWinCode"].s;
    fw_latest = (int)m["firmware"]["b"]["build"].n;     // 固件库里最新的 S3-B 固件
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
        trace("检查更新失败：%ls", f.msg.c_str());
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
    if (!error.empty()) trace("更新失败：%ls", error.c_str());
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
        if ((long long)d.size() != size || sha256(d) != want || d.size() < 2 || d[0] != 'M' || d[1] != 'Z') fail(L"下载的档案校验不符，请再试一次");
        // 执行中的 exe 不能覆写，但可以改名：自己改成 .old，新的放到原本的档名
        std::wstring exe = exe_path(), fresh = exe + L".new", old = exe + L".old";
        if (!write_file(fresh, d)) fail(L"程式所在的资料夹不能写入。请把程式移到桌面再打开，或用浏览器下载");
        if (!MoveFileExW(exe.c_str(), old.c_str(), MOVEFILE_REPLACE_EXISTING)) {
            DeleteFileW(fresh.c_str());
            fail(L"换不掉旧的程式档（可能被防毒软体挡住），请用浏览器下载");
        }
        if (!MoveFileExW(fresh.c_str(), exe.c_str(), 0)) {
            MoveFileExW(old.c_str(), exe.c_str(), 0);
            DeleteFileW(fresh.c_str());
            fail(L"换不掉旧的程式档（可能被防毒软体挡住），请用浏览器下载");
        }
        trace("已换成新版，准备重新打开");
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
static bool old_left;               // 还有换下来的旧程式档没删
static ULONGLONG born;

bool update::after_restart(const wchar_t *cmd)
{
    born = GetTickCount64();
    old_left = true;
    const wchar_t *p = wcsstr(cmd, L"--updated ");
    if (p) {                                        // 等旧的程式放开视窗和 COM 口，才不会被当成重复开启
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
    DeleteFileW((cache_dir() + L"\\update.json").c_str());     // 1.3.0 留下的，没有签名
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
    if (GetTickCount64() - born > 2000) {           // 视窗开著、画过几次画面了：新版没问题，叫旧的程式可以走了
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
        trace("新版打不开：%lu", GetLastError());
        revert();
        finish(FAILED, L"新版在这台电脑打不开，已经换回原本的版本，可以照常使用");
        return false;
    }
    CloseHandle(pi.hThread);
    child = pi.hProcess;
    return true;
}

// 把换下来的旧程式档换回来，记住这一版在这台电脑不能用（不再强制，自己按更新还是可以再试）
void update::revert()
{
    std::wstring exe = exe_path(), old = exe + L".old", broken = exe + L".bad";
    bool ok = MoveFileExW(exe.c_str(), broken.c_str(), MOVEFILE_REPLACE_EXISTING) && MoveFileExW(old.c_str(), exe.c_str(), 0);
    if (!ok) MoveFileExW(broken.c_str(), exe.c_str(), 0);
    else DeleteFileW(broken.c_str());
    trace("换回旧版%s", ok ? "" : "失败");
    Guard g;
    if (ok) { swapped = false; write_number(L"\\bad.txt", bad = code); judge(); }
}

void update::watch()
{
    if (!child) return;
    SetEvent(ev_left);
    HANDLE h[2] = {ev_ok, child};
    DWORD r = WaitForMultipleObjects(2, h, FALSE, 120000);
    if (r != WAIT_OBJECT_0 + 1) return;              // 跑起来了；或是过了两分钟还开著，不动它
    trace("新版一打开就关掉了");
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
