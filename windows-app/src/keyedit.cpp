// 电脑端「键位」页的局域网服务和协议状态机（不做界面、不解码图片、不用第三方 JSON）。
//
// 协议和手机端 android-app/src/com/diy/keymapper/PcLink.java、PcLinkService.java 完全对应：
//   UDP 47820：手机广播 ASCII "KMSCREEN1"，电脑回 {"proto":1,"port":47821,"name":"延迟键鼠映射"}
//   TCP 47821：每帧 = 4 字节小端负载长度 + 1 字节类型 + 负载
//     HELLO(1) → 电脑等到 UI 调 accept()/reject() → ACCEPT(6) / REJECT(7)
//     手机再发 PROFILE(2) 和 SHOT(3)（顺序不定），之后每 9 秒发 PING(8)，电脑回 PONG(9)
//     电脑发 UPDATE(4)，手机回 RESULT(5)；手机结束会话发 BYE(10)
//
// 线程：一个 UDP 线程、一个 TCP 线程（accept 后串行处理当前这一个连接）。所有共享状态都放在 g_m 锁里；
// 网络线程从不碰 UI，只调用 notify_ui()（内部是 PostMessageW(notify, WM_KEYEDIT, 0, 0)）。
//
// 注意：winsock2.h 必须在 windows.h 之前包含；app.h 会包含 windows.h，所以这里先包含 winsock2.h/ws2tcpip.h，
// 并在之前定义好 WIN32_LEAN_AND_MEAN、NOMINMAX（否则 windows.h 里的 min/max 宏会影响标准库）。
#ifndef WIN32_LEAN_AND_MEAN
#define WIN32_LEAN_AND_MEAN
#endif
#ifndef NOMINMAX
#define NOMINMAX
#endif
#include <winsock2.h>
#include <ws2tcpip.h>
#include "keyedit.h"
#include "net.h"                    // parse_json()、wide()

#include <algorithm>
#include <atomic>
#include <chrono>
#include <cmath>
#include <condition_variable>
#include <cstdio>
#include <cstring>
#include <iomanip>
#include <locale>
#include <memory>
#include <mutex>
#include <sstream>
#include <thread>
#include <utility>
#include <vector>

namespace keyedit {
namespace {

// ================================================================ 常量

const int UDP_PORT = 47820;
const int TCP_PORT = 47821;
const uint32_t MAX_FRAME = 128u * 1024u * 1024u;        // 和手机端 PcLink.MAX_FRAME 一样

// 帧类型，和 PcLink.java 的常量一致
enum : uint8_t {
    F_HELLO = 1, F_PROFILE = 2, F_SHOT = 3, F_UPDATE = 4, F_RESULT = 5,
    F_ACCEPT = 6, F_REJECT = 7, F_PING = 8, F_PONG = 9, F_BYE = 10
};

// 等待 UI 决定的结果：1/2 由 accept()/reject() 写入 g_decision，3–5 由网络线程内部使用
enum : int {
    DEC_NONE = 0, DEC_ACCEPT = 1, DEC_REJECT = 2,
    RES_TIMEOUT = 3, RES_DISCONNECT = 4, RES_STOP = 5
};

// 一次挂起的 UPDATE（同一时间只允许一个，syncBusy 保护）
struct Pending {
    bool has = false;               // 有请求在等 RESULT
    bool sent = false;              // 网络线程已经把它发出去（has 仍为 true，等 RESULT 回来提交）
    std::string json;               // 待发送的 UPDATE JSON，发出后清空
    Profile profile;                // 已经夹到手机接受范围内的整份键位，成功后提交到 State
};

// ================================================================ 全局状态

std::mutex g_life;                  // 串行化 start()/stop()
bool g_active = false;              // 正在监听（受 g_life 保护）
bool g_wsa = false;                 // 本模块是否已 WSAStartup（受 g_life 保护）

std::atomic<bool> g_run{false};     // 线程运行标志；stop() 先置 false 再关 socket、join
std::atomic<SOCKET> g_udp{INVALID_SOCKET};      // UDP 监听 socket
std::atomic<SOCKET> g_listen{INVALID_SOCKET};   // TCP 监听 socket
std::atomic<SOCKET> g_client{INVALID_SOCKET};   // 当前 TCP 连接（供 stop() 关闭来解除 recv 阻塞）

std::thread g_udp_thread, g_tcp_thread;

std::mutex g_m;                     // 保护下面所有状态；网络线程和 UI 都只短暂持有
std::condition_variable g_cv;       // accept()/reject()、stop() 叫醒等待决定的网络线程
State g_st;                         // 对 UI 的公开状态
HWND g_notify = nullptr;            // 通知窗口（start 传入）
int g_decision = DEC_NONE;          // UI 的决定：DEC_NONE / DEC_ACCEPT / DEC_REJECT
Pending g_pending;                  // 当前挂起的 UPDATE
bool g_profileReady = false;        // 当前这一次连接是否已收到可用的 PROFILE（防止拿上一次会话的数据去同步）

// ================================================================ 小工具

// wstring → UTF-8（和 net.cpp 的 wide() 反向）。用于 JSON 里的中文游戏名/设备名。
std::string utf8(const std::wstring &w)
{
    if (w.empty()) return {};
    int n = WideCharToMultiByte(CP_UTF8, 0, w.data(), (int)w.size(), nullptr, 0, nullptr, nullptr);
    if (n <= 0) return {};
    std::string s((size_t)n, '\0');
    WideCharToMultiByte(CP_UTF8, 0, w.data(), (int)w.size(), &s[0], n, nullptr, nullptr);
    return s;
}

// JSON 字符串转义（输入是 UTF-8，非 ASCII 字节原样保留，合法 JSON）。
std::string json_quote(const std::string &s)
{
    std::string o;
    o.reserve(s.size() + 2);
    o.push_back('"');
    for (unsigned char c : s) {
        switch (c) {
        case '"': o += "\\\""; break;
        case '\\': o += "\\\\"; break;
        case '\b': o += "\\b"; break;
        case '\f': o += "\\f"; break;
        case '\n': o += "\\n"; break;
        case '\r': o += "\\r"; break;
        case '\t': o += "\\t"; break;
        default:
            if (c < 0x20) {
                char b[8];
                std::snprintf(b, sizeof b, "\\u%04x", (unsigned)c);
                o += b;
            } else {
                o.push_back((char)c);
            }
        }
    }
    o.push_back('"');
    return o;
}

// 浮点数转 JSON 文本：固定 6 位小数，强制 classic locale，不受系统区域设置影响（小数点永远是 '.'）。
std::string fmt_num(float v)
{
    std::ostringstream os;
    os.imbue(std::locale::classic());
    os << std::fixed << std::setprecision(6) << v;
    return os.str();
}

// 夹到 [lo, hi]；NaN 也回到 lo（和手机端 clamp() 一样）
float clamp_range(float v, float lo, float hi)
{
    if (!(v >= lo)) return lo;
    if (v > hi) return hi;
    return v;
}

// 游标灵敏度：手机 applyUpdate 会先夹到 0.3–3.5，再按 1/16 倍频程取整（Profile.snapCursorSens）。
// 电脑这边发送前也做同样处理，成功后 State 才能和手机实际保存的值一致。
float snap_cursor_sens(float s)
{
    s = clamp_range(s, .3f, 3.5f);
    long v = std::lround(32.0 + 16.0 * std::log2((double)s));
    if (v < 1) v = 1;
    if (v > 63) v = 63;
    return (float)std::pow(2.0, (v - 32) / 16.0);
}

// 通知 UI；不能持有 g_m 调用（PostMessage 本身不阻塞，但避免锁顺序问题）。
void notify_ui()
{
    HWND h;
    {
        std::lock_guard<std::mutex> lk(g_m);
        h = g_notify;
    }
    if (h) PostMessageW(h, WM_KEYEDIT, 0, 0);
}

// ================================================================ JSON 取值（parse_json 返回的 Json）

const Json *member(const Json &o, const char *key)
{
    if (o.t != Json::OBJ) return nullptr;
    auto it = o.o.find(key);
    return it == o.o.end() ? nullptr : &it->second;
}

std::string str_field(const Json &o, const char *key, const char *def = "")
{
    const Json *v = member(o, key);
    return v && v->t == Json::STR ? v->s : std::string(def);
}

std::wstring wstr_field(const Json &o, const char *key)
{
    const Json *v = member(o, key);
    return v && v->t == Json::STR ? wide(v->s) : std::wstring();
}

double num_field(const Json &o, const char *key, double def)
{
    const Json *v = member(o, key);
    if (!v) return def;
    if (v->t == Json::NUM || v->t == Json::BOOL) return v->n;
    return def;
}

int int_field(const Json &o, const char *key, int def)
{
    const Json *v = member(o, key);
    if (!v || (v->t != Json::NUM && v->t != Json::BOOL)) return def;
    return (int)v->n;
}

bool bool_field(const Json &o, const char *key, bool def)
{
    const Json *v = member(o, key);
    if (!v) return def;
    if (v->t == Json::BOOL || v->t == Json::NUM) return v->n != 0;
    return def;
}

// ================================================================ Socket 收发（都检查 g_run，stop() 时能尽快退出）

// 等可读：1 = 可读，0 = 超时，-1 = 出错/停止
int wait_readable(SOCKET s, int ms)
{
    if (s == INVALID_SOCKET) return -1;
    fd_set rd;
    FD_ZERO(&rd);
    FD_SET(s, &rd);
    timeval tv;
    tv.tv_sec = ms / 1000;
    tv.tv_usec = (ms % 1000) * 1000;
    int n = ::select(0, &rd, nullptr, nullptr, &tv);
    if (n == SOCKET_ERROR) return -1;
    return n > 0 ? 1 : 0;
}

// 等可写：1 = 可写，0 = 超时，-1 = 出错/停止
int wait_writable(SOCKET s, int ms)
{
    if (s == INVALID_SOCKET) return -1;
    fd_set wr;
    FD_ZERO(&wr);
    FD_SET(s, &wr);
    timeval tv;
    tv.tv_sec = ms / 1000;
    tv.tv_usec = (ms % 1000) * 1000;
    int n = ::select(0, nullptr, &wr, nullptr, &tv);
    if (n == SOCKET_ERROR) return -1;
    return n > 0 ? 1 : 0;
}

// 收满 len 字节。limited 为 true 时超过 deadline 就失败；无论哪种模式都每 200ms 检查一次 g_run。
bool recv_all(SOCKET s, char *buf, int len, bool limited, std::chrono::steady_clock::time_point deadline)
{
    int got = 0;
    while (got < len) {
        if (!g_run.load()) return false;
        int wait = 200;
        if (limited) {
            auto now = std::chrono::steady_clock::now();
            if (now >= deadline) return false;
            auto left = std::chrono::duration_cast<std::chrono::milliseconds>(deadline - now).count();
            if (left < wait) wait = left < 1 ? 1 : (int)left;
        }
        int r = wait_readable(s, wait);
        if (r < 0) return false;
        if (r == 0) continue;
        int n = ::recv(s, buf + got, len - got, 0);
        if (n <= 0) return false;
        got += n;
    }
    return true;
}

// 读一帧：4 字节小端长度 + 1 字节类型 + 负载。total_ms = 0 表示不限时（仍会被 stop 打断）。
bool read_frame(SOCKET s, uint8_t &type, std::vector<uint8_t> &payload, int total_ms)
{
    bool limited = total_ms > 0;
    auto deadline = std::chrono::steady_clock::now() + std::chrono::milliseconds(total_ms > 0 ? total_ms : 0);
    uint8_t head[5];
    if (!recv_all(s, (char *)head, 5, limited, deadline)) return false;
    uint32_t len = (uint32_t)head[0] | ((uint32_t)head[1] << 8) | ((uint32_t)head[2] << 16) | ((uint32_t)head[3] << 24);
    if (len > MAX_FRAME) return false;
    payload.resize((size_t)len);
    if (len && !recv_all(s, (char *)payload.data(), (int)len, limited, deadline)) return false;
    type = head[4];
    return true;
}

// 发满 len 字节（阻塞 socket + select 等可写；stop() 关 socket 或 g_run=false 都会让这里退出）。
bool send_all(SOCKET s, const char *buf, int len)
{
    int sent = 0;
    while (sent < len) {
        if (!g_run.load()) return false;
        int r = wait_writable(s, 200);
        if (r < 0) return false;
        if (r == 0) continue;
        int n = ::send(s, buf + sent, len - sent, 0);
        if (n <= 0) return false;
        sent += n;
    }
    return true;
}

bool send_frame(SOCKET s, uint8_t type, const std::string &payload)
{
    if (payload.size() > MAX_FRAME) return false;
    uint32_t n = (uint32_t)payload.size();              // 手机端按小端读
    uint8_t head[5];
    head[0] = (uint8_t)(n & 0xFF);
    head[1] = (uint8_t)((n >> 8) & 0xFF);
    head[2] = (uint8_t)((n >> 16) & 0xFF);
    head[3] = (uint8_t)((n >> 24) & 0xFF);
    head[4] = type;
    if (!send_all(s, (const char *)head, 5)) return false;
    if (!payload.empty() && !send_all(s, payload.data(), (int)payload.size())) return false;
    return true;
}

// 关闭所有当前 socket（start 失败、stop 时用）。停止过程中网络线程可能还在使用旧句柄，这里只负责关。
void close_sockets()
{
    SOCKET s = g_udp.exchange(INVALID_SOCKET);
    if (s != INVALID_SOCKET) ::closesocket(s);
    s = g_listen.exchange(INVALID_SOCKET);
    if (s != INVALID_SOCKET) ::closesocket(s);
    s = g_client.exchange(INVALID_SOCKET);
    if (s != INVALID_SOCKET) ::closesocket(s);
}

// 只关当前连接（TCP 线程一次会话结束时用）；和 stop() 竞争时只有一边能拿到有效句柄，不会 double close。
void close_current_client()
{
    SOCKET s = g_client.exchange(INVALID_SOCKET);
    if (s != INVALID_SOCKET) ::closesocket(s);
}

// ================================================================ 状态处理

// 解析失败的统一入口：写 error 并通知 UI（不改变连接和其他数据）。
void report_error(const std::wstring &msg)
{
    {
        std::lock_guard<std::mutex> lk(g_m);
        g_st.error = msg;
    }
    notify_ui();
}

// 一次 TCP 会话结束（拒绝/超时/断开/停止）后复位与连接相关的状态。
// 注意：故意保留 image、nodes、session、hash、game 等，让 UI 还能看最后一次收到的内容。
void drop_connection_state()
{
    std::lock_guard<std::mutex> lk(g_m);
    bool wasBusy = g_st.syncBusy;
    g_st.waiting = false;
    g_st.connected = false;
    g_st.syncBusy = false;
    if (wasBusy) {                      // 同步还没等到 RESULT 就断了：保留原 hash/编辑，提示失败
        g_st.syncOk = false;
        g_st.syncText = L"手机已断开，同步没有完成";
    }
    g_decision = DEC_NONE;
    g_pending = Pending{};
    g_profileReady = false;
}

std::string bool_json(bool v) { return v ? "true" : "false"; }

int clamp_int(int v, int lo, int hi) { return v < lo ? lo : v > hi ? hi : v; }

/** 把待发送的整份键位夹到手机 Store.fromJson / 固件写入能接受的范围。 */
Profile normalize_profile(const Profile &in, const State &st)
{
    Profile p = in;
    if (!st.gameName.empty()) p.gameName = st.gameName;
    p.profileRotation = clamp_int(p.profileRotation, 0, 3);
    p.profileW = p.profileW > 0 ? clamp_int(p.profileW, 1, 65535) : (st.screenW > 0 ? st.screenW : 2400);
    p.profileH = p.profileH > 0 ? clamp_int(p.profileH, 1, 65535) : (st.screenH > 0 ? st.screenH : 1080);
    p.toggleCode = clamp_int(p.toggleCode, 0, 255);
    p.cursorX = clamp_range(p.cursorX, 0, 1);
    p.cursorY = clamp_range(p.cursorY, 0, 1);
    p.cursorSens = snap_cursor_sens(p.cursorSens);
    for (int &c : p.joyCodes) c = clamp_int(c, 0, 255);
    p.joyX = clamp_range(p.joyX, 0, 1);
    p.joyY = clamp_range(p.joyY, 0, 1);
    p.joyR = clamp_range(p.joyR, .04f, .4f);
    p.lookX = clamp_range(p.lookX, 0, 1);
    p.lookY = clamp_range(p.lookY, 0, 1);
    p.lookW = clamp_range(p.lookW, 0, 1);
    p.lookH = clamp_range(p.lookH, 0, 1);
    p.sensX = clamp_range(p.sensX, .05f, 10.f);
    p.sensY = clamp_range(p.sensY, .05f, 10.f);
    p.lookMode = clamp_int(p.lookMode, 0, 2);
    p.touchMs = clamp_int(p.touchMs, 0, 20);
    p.sprintAngle = clamp_int(p.sprintAngle, 0, 80);
    p.sprintReach = clamp_range(p.sprintReach, 1.1f, 8.f);
    p.sprintSize = clamp_range(p.sprintSize, 0, .3f);
    p.joyRangeX = clamp_range(p.joyRangeX, 0, 1);
    p.joyRangeY = clamp_range(p.joyRangeY, 0, 1);
    p.joyRangeW = clamp_range(p.joyRangeW, 0, 1);
    p.joyRangeH = clamp_range(p.joyRangeH, 0, 1);
    if (p.nodes.size() > (size_t)keyedit::MAX_NODES) p.nodes.resize(keyedit::MAX_NODES);
    for (Node &n : p.nodes) {
        n.type = clamp_int(n.type, 1, 5);
        n.code = clamp_int(n.code, 0, 255);
        n.x = clamp_range(n.x, 0, 1);
        n.y = clamp_range(n.y, 0, 1);
        n.x2 = clamp_range(n.x2, 0, 1);
        n.y2 = clamp_range(n.y2, 0, 1);
        n.size = clamp_range(n.size, .002f, .5f);
        n.menuR = clamp_range(n.menuR, 0, 1);
        n.menuSens = clamp_range(n.menuSens, .2f, 5.f);
        n.mode = clamp_int(n.mode, 0, 3);
        n.holdMs = clamp_int(n.holdMs, 0, 5000);
        n.repeatMs = clamp_int(n.repeatMs, 45, 5000);
        n.radius = clamp_int(n.radius, 1, 255);
    }
    return p;
}

/** 手机 Store.toJson(Profile) 对应的完整 JSON；手机端用 Store.fromJson 读回。 */
std::string profile_json(const Profile &p)
{
    std::ostringstream os;
    os.imbue(std::locale::classic());
    os << "{\"name\":" << json_quote(utf8(p.gameName))
       << ",\"rotation\":" << p.profileRotation
       << ",\"w\":" << p.profileW
       << ",\"h\":" << p.profileH
       << ",\"toggle\":" << p.toggleCode
       << ",\"cursorHold\":" << bool_json(p.cursorHold)
       << ",\"joyOn\":" << bool_json(p.joyOn)
       << ",\"joyX\":" << fmt_num(p.joyX)
       << ",\"joyY\":" << fmt_num(p.joyY)
       << ",\"joyR\":" << fmt_num(p.joyR)
       << ",\"joyCodes\":[" << p.joyCodes[0] << ',' << p.joyCodes[1] << ',' << p.joyCodes[2] << ',' << p.joyCodes[3] << ']'
       << ",\"sprintOn\":" << bool_json(p.sprintOn)
       << ",\"sprintReach\":" << fmt_num(p.sprintReach)
       << ",\"sprintSize\":" << fmt_num(p.sprintSize)
       << ",\"sprintAngle\":" << p.sprintAngle
       << ",\"sprintToggle\":" << bool_json(p.sprintToggle)
       << ",\"cursorSens\":" << fmt_num(p.cursorSens)
       << ",\"joyRangeOn\":" << bool_json(p.joyRangeOn)
       << ",\"joyRangeX\":" << fmt_num(p.joyRangeX)
       << ",\"joyRangeY\":" << fmt_num(p.joyRangeY)
       << ",\"joyRangeW\":" << fmt_num(p.joyRangeW)
       << ",\"joyRangeH\":" << fmt_num(p.joyRangeH)
       << ",\"cursorX\":" << fmt_num(p.cursorX)
       << ",\"cursorY\":" << fmt_num(p.cursorY)
       << ",\"lookOn\":" << bool_json(p.lookOn)
       << ",\"lookX\":" << fmt_num(p.lookX)
       << ",\"lookY\":" << fmt_num(p.lookY)
       << ",\"lookW\":" << fmt_num(p.lookW)
       << ",\"lookH\":" << fmt_num(p.lookH)
       << ",\"sensX\":" << fmt_num(p.sensX)
       << ",\"sensY\":" << fmt_num(p.sensY)
       << ",\"lookMode\":" << p.lookMode
       << ",\"touchMs\":" << p.touchMs
       << ",\"nodes\":[";
    for (size_t i = 0; i < p.nodes.size(); i++) {
        if (i) os << ',';
        const Node &n = p.nodes[i];
        os << "{\"type\":" << n.type
           << ",\"code\":" << n.code
           << ",\"x\":" << fmt_num(n.x)
           << ",\"y\":" << fmt_num(n.y)
           << ",\"x2\":" << fmt_num(n.x2)
           << ",\"y2\":" << fmt_num(n.y2)
           << ",\"size\":" << fmt_num(n.size)
           << ",\"menuR\":" << fmt_num(n.menuR)
           << ",\"menuSens\":" << fmt_num(n.menuSens)
           << ",\"mode\":" << n.mode
           << ",\"holdMs\":" << n.holdMs
           << ",\"repeatMs\":" << n.repeatMs
           << ",\"radius\":" << n.radius
           << ",\"bagHold\":" << bool_json(n.bagHold)
           << ",\"stopRun\":" << bool_json(n.stopRun) << '}';
    }
    os << "]}";
    return os.str();
}

// 构建 UPDATE JSON：保留旧的字段给旧手机，同时附带完整 profile 给新版手机整份保存。
// 调用时 g_m 必须已锁上。
std::string build_update_locked(const Profile &in, Pending &p)
{
    Profile p2 = normalize_profile(in, g_st);
    p.profile = p2;
    std::ostringstream os;
    os.imbue(std::locale::classic());
    os << "{\"session\":" << json_quote(g_st.session)
       << ",\"hash\":" << json_quote(g_st.hash)
       << ",\"game\":" << g_st.game
       << ",\"name\":" << json_quote(utf8(p2.gameName))
       << ",\"sensX\":" << fmt_num(p2.sensX)
       << ",\"sensY\":" << fmt_num(p2.sensY)
       << ",\"cursorSens\":" << fmt_num(p2.cursorSens)
       << ",\"nodes\":[";
    for (size_t i = 0; i < p2.nodes.size(); i++) {
        if (i) os << ',';
        const Node &n = p2.nodes[i];
        os << "{\"x\":" << fmt_num(n.x)
           << ",\"y\":" << fmt_num(n.y)
           << ",\"x2\":" << fmt_num(n.x2)
           << ",\"y2\":" << fmt_num(n.y2)
           << ",\"menuSens\":" << fmt_num(n.menuSens) << '}';
    }
    os << "],\"profile\":" << profile_json(p2) << '}';
    return os.str();
}

// RESULT 成功：手机已保存并应用了整份键位，电脑端 State 也提交同一份内容。
// 调用时 g_m 必须已锁上。
void apply_pending_locked()
{
    if (!g_pending.has) return;
    static_cast<Profile &>(g_st) = g_pending.profile;
}

// PROFILE：更新会话、游戏、分辨率/方向、键位和灵敏度等。解析失败只记录 error，保留旧数据。
void on_profile(const std::vector<uint8_t> &payload)
{
    Json meta = parse_json(payload);
    if (meta.t != Json::OBJ) {
        report_error(L"手机发来的键位资料无法解析");
        return;
    }
    const Json *prof = member(meta, "profile");
    if (!prof || prof->t != Json::OBJ) {
        report_error(L"手机发来的键位资料不完整");
        return;
    }
    const Json *nodesj = member(*prof, "nodes");
    if (!nodesj || nodesj->t != Json::ARR) {
        report_error(L"手机发来的键位资料里没有键位");
        return;
    }
    const Json *labels = member(meta, "labels");
    bool labelsArr = labels && labels->t == Json::ARR;

    // 先在局部变量里把整份资料读好、校验完，最后一起在锁内提交，避免解析到一半把 State 弄成半套。
    std::string session = str_field(meta, "session");
    std::string hash = str_field(meta, "hash");
    int game = int_field(meta, "game", 0);
    std::wstring gameName = wstr_field(meta, "name");
    if (gameName.empty()) gameName = wstr_field(*prof, "name");
    int rotation = int_field(meta, "rotation", 0);
    int screenW = int_field(meta, "screenW", 0);
    int screenH = int_field(meta, "screenH", 0);
    int imageW = int_field(meta, "imageW", 0);
    int imageH = int_field(meta, "imageH", 0);
    int density = int_field(meta, "density", 0);
    std::string mime = str_field(meta, "mime");

    float sensX = (float)num_field(*prof, "sensX", 1);
    float sensY = (float)num_field(*prof, "sensY", 1);
    float cursorSens = (float)num_field(*prof, "cursorSens", 1);
    bool joyOn = bool_field(*prof, "joyOn", true);
    float joyX = (float)num_field(*prof, "joyX", .17f);
    float joyY = (float)num_field(*prof, "joyY", .72f);
    float joyR = (float)num_field(*prof, "joyR", .14f);
    bool lookOn = bool_field(*prof, "lookOn", true);
    float lookX = (float)num_field(*prof, "lookX", .48f);
    float lookY = (float)num_field(*prof, "lookY", .12f);
    float lookW = (float)num_field(*prof, "lookW", .34f);
    float lookH = (float)num_field(*prof, "lookH", .62f);
    float cursorX = (float)num_field(*prof, "cursorX", .5f);
    float cursorY = (float)num_field(*prof, "cursorY", .5f);
    int profileRotation = int_field(*prof, "rotation", 0);
    int profileW = int_field(*prof, "w", screenW);
    int profileH = int_field(*prof, "h", screenH);
    int toggleCode = int_field(*prof, "toggle", 0x35);
    bool cursorHold = bool_field(*prof, "cursorHold", false);
    int sprintAngle = int_field(*prof, "sprintAngle", 45);
    int joyCodes[4] = {0x1A, 0x04, 0x16, 0x07};
    const Json *jc = member(*prof, "joyCodes");
    if (jc && jc->t == Json::ARR) {
        for (int i = 0; i < 4 && i < (int)jc->a.size(); i++)
            if (jc->a[i].t == Json::NUM || jc->a[i].t == Json::BOOL) joyCodes[i] = (int)jc->a[i].n;
    }
    bool sprintOn = bool_field(*prof, "sprintOn", false);
    float sprintReach = (float)num_field(*prof, "sprintReach", 2.8f);
    float sprintSize = (float)num_field(*prof, "sprintSize", 0.f);
    bool sprintToggle = bool_field(*prof, "sprintToggle", false);
    bool joyRangeOn = bool_field(*prof, "joyRangeOn", false);
    float joyRangeX = (float)num_field(*prof, "joyRangeX", .04f);
    float joyRangeY = (float)num_field(*prof, "joyRangeY", .38f);
    float joyRangeW = (float)num_field(*prof, "joyRangeW", .3f);
    float joyRangeH = (float)num_field(*prof, "joyRangeH", .58f);
    int lookMode = int_field(*prof, "lookMode", 0);
    int touchMs = int_field(*prof, "touchMs", 0);

    std::vector<Node> nodes;
    nodes.reserve(nodesj->a.size());
    for (size_t i = 0; i < nodesj->a.size(); i++) {
        const Json &nj = nodesj->a[i];
        if (nj.t != Json::OBJ) {
            report_error(L"手机发来的键位资料里有无法解析的键位");
            return;
        }
        Node n;
        n.type = int_field(nj, "type", n.type);
        n.code = int_field(nj, "code", n.code);
        n.x = (float)num_field(nj, "x", n.x);
        n.y = (float)num_field(nj, "y", n.y);
        n.x2 = (float)num_field(nj, "x2", n.x2);
        n.y2 = (float)num_field(nj, "y2", n.y2);
        n.size = (float)num_field(nj, "size", n.size);
        n.menuR = (float)num_field(nj, "menuR", n.menuR);
        n.menuSens = (float)num_field(nj, "menuSens", n.menuSens);
        n.mode = int_field(nj, "mode", n.mode);
        n.holdMs = int_field(nj, "holdMs", n.holdMs);
        n.repeatMs = int_field(nj, "repeatMs", n.repeatMs);
        n.radius = int_field(nj, "radius", n.radius);
        n.bagHold = bool_field(nj, "bagHold", n.bagHold);
        n.stopRun = bool_field(nj, "stopRun", n.stopRun);
        if (labelsArr && i < labels->a.size() && labels->a[i].t == Json::STR) n.label = wide(labels->a[i].s);
        nodes.push_back(std::move(n));
    }

    {
        std::lock_guard<std::mutex> lk(g_m);
        g_st.session = std::move(session);
        g_st.hash = std::move(hash);
        g_st.game = game;
        g_st.gameName = std::move(gameName);
        g_st.rotation = rotation;
        g_st.screenW = screenW;
        g_st.screenH = screenH;
        g_st.imageW = imageW;
        g_st.imageH = imageH;
        g_st.density = density;
        g_st.mime = std::move(mime);
        g_st.sensX = sensX;
        g_st.sensY = sensY;
        g_st.cursorSens = cursorSens;
        g_st.joyOn = joyOn;
        g_st.joyX = joyX;
        g_st.joyY = joyY;
        g_st.joyR = joyR;
        g_st.lookOn = lookOn;
        g_st.lookX = lookX;
        g_st.lookY = lookY;
        g_st.lookW = lookW;
        g_st.lookH = lookH;
        g_st.cursorX = cursorX;
        g_st.cursorY = cursorY;
        g_st.profileRotation = profileRotation;
        g_st.profileW = profileW;
        g_st.profileH = profileH;
        g_st.toggleCode = toggleCode;
        g_st.cursorHold = cursorHold;
        for (int i = 0; i < 4; i++) g_st.joyCodes[i] = joyCodes[i];
        g_st.sprintOn = sprintOn;
        g_st.sprintReach = sprintReach;
        g_st.sprintSize = sprintSize;
        g_st.sprintToggle = sprintToggle;
        g_st.sprintAngle = sprintAngle;
        g_st.joyRangeOn = joyRangeOn;
        g_st.joyRangeX = joyRangeX;
        g_st.joyRangeY = joyRangeY;
        g_st.joyRangeW = joyRangeW;
        g_st.joyRangeH = joyRangeH;
        g_st.lookMode = lookMode;
        g_st.touchMs = touchMs;
        g_st.nodes = std::move(nodes);
        g_st.profileRev++;
        g_st.error.clear();
        g_profileReady = true;              // 这一版会话现在可以接收电脑的 UPDATE 了
    }
    notify_ui();
}

// SHOT：原始图片字节，直接换 shared_ptr（不解析、不解码）。
void on_shot(std::vector<uint8_t> &&payload)
{
    auto img = std::make_shared<std::vector<uint8_t>>(std::move(payload));
    {
        std::lock_guard<std::mutex> lk(g_m);
        g_st.image = std::move(img);
        g_st.imageRev++;
    }
    notify_ui();
}

// RESULT：{"ok":true,"hash":"新hash","board":true/false} 或 {"ok":false,"error":"..."}
void on_result(const std::vector<uint8_t> &payload)
{
    Json j = parse_json(payload);
    bool malformed = j.t != Json::OBJ;
    bool ok = false, hasBoard = false, board = false;
    std::string newHash;
    std::wstring err, note;
    if (!malformed) {
        ok = bool_field(j, "ok", false);
        if (ok) {
            newHash = str_field(j, "hash");
            note = wide(str_field(j, "note"));
            if (member(j, "board")) {
                hasBoard = true;
                board = bool_field(j, "board", false);
            }
        } else {
            std::string e = str_field(j, "error");
            err = e.empty() ? std::wstring(L"手机没有接受这次修改") : wide(e);
        }
    }

    {
        std::lock_guard<std::mutex> lk(g_m);
        g_st.syncBusy = false;
        if (malformed) {
            // 结果看不懂：同步算失败，保留原 hash 和本地编辑
            g_st.syncOk = false;
            g_pending = Pending{};
            g_st.error = L"手机返回的同步结果无法解析";
            g_st.syncText = g_st.error;
        } else if (ok) {
            g_st.syncOk = true;
            if (!newHash.empty()) g_st.hash = newHash;      // 只有成功才换成手机算的新 hash
            if (hasBoard) g_st.board = board;
            apply_pending_locked();                         // 手机已应用，本机 State 也提交同一份修改
            g_pending = Pending{};
            g_st.error.clear();
            if (!note.empty()) g_st.syncText = L"已同步到手机：" + note;
            else g_st.syncText = g_st.board ? L"已同步到手机，并写入板子" : L"已同步到手机（手机未连接板子）";
        } else {
            // 失败：不替换本地编辑、保留原 hash，把手机给的原因显示出来
            g_st.syncOk = false;
            g_pending = Pending{};
            g_st.error = err;
            g_st.syncText = L"同步失败：" + err;
        }
    }
    notify_ui();
}

// ================================================================ 等待 UI 允许

// 读 HELLO（最多等 15 秒），顺带在允许前回手机的 PING。bad = 收到 HELLO 但 JSON 看不懂。
bool wait_hello(SOCKET s, std::wstring &device, bool &bad)
{
    bad = false;
    auto deadline = std::chrono::steady_clock::now() + std::chrono::seconds(15);
    for (;;) {
        if (!g_run.load()) return false;
        auto now = std::chrono::steady_clock::now();
        if (now >= deadline) return false;
        auto left = std::chrono::duration_cast<std::chrono::milliseconds>(deadline - now).count();
        int r = wait_readable(s, left > 100 ? 100 : (left < 1 ? 1 : (int)left));
        if (r < 0) return false;
        if (r == 0) continue;
        uint8_t type = 0;
        std::vector<uint8_t> payload;
        if (!read_frame(s, type, payload, 5000)) return false;
        if (type == F_HELLO) {
            Json j = parse_json(payload);
            if (j.t != Json::OBJ) {
                bad = true;
                return false;
            }
            device = wstr_field(j, "device");
            return true;
        }
        if (type == F_PING) {
            std::string sid;
            {
                std::lock_guard<std::mutex> lk(g_m);
                sid = g_st.session;
            }
            if (!send_frame(s, F_PONG, sid)) return false;
            continue;
        }
        if (type == F_BYE) return false;
        // 允许之前手机不该发别的；忽略未知帧，继续等 HELLO
    }
}

// 等 UI 调 accept()/reject()，最多 120 秒。同时也盯着 socket：手机断开、发 PING、发 BYE 都要及时处理。
// 返回 DEC_ACCEPT/DEC_REJECT/RES_TIMEOUT/RES_DISCONNECT/RES_STOP。
// 拿到 UI 决定或超时/断开时，会在锁内把 waiting 置 false（这样 UI 不会再重复决定）。
int wait_decision(SOCKET s)
{
    auto deadline = std::chrono::steady_clock::now() + std::chrono::seconds(120);
    for (;;) {
        if (!g_run.load()) {
            std::lock_guard<std::mutex> lk(g_m);
            g_st.waiting = false;
            g_decision = DEC_NONE;
            return RES_STOP;
        }
        int d = DEC_NONE;
        {
            std::lock_guard<std::mutex> lk(g_m);
            if (g_decision != DEC_NONE) {
                d = g_decision;
                g_decision = DEC_NONE;
                g_st.waiting = false;
            } else if (std::chrono::steady_clock::now() >= deadline) {
                g_st.waiting = false;
                g_decision = DEC_NONE;
                return RES_TIMEOUT;
            }
        }
        if (d != DEC_NONE) return d;

        // 睡最多 100ms，等 UI 决定或 stop；醒来后去检查 socket
        {
            std::unique_lock<std::mutex> lk(g_m);
            auto left = std::chrono::duration_cast<std::chrono::milliseconds>(deadline - std::chrono::steady_clock::now()).count();
            if (left > 0) {
                std::chrono::milliseconds step(left > 100 ? 100 : left);
                g_cv.wait_for(lk, step, [] { return g_decision != DEC_NONE || !g_run.load(); });
            }
        }
        if (!g_run.load()) continue;

        int r = wait_readable(s, 0);
        if (r < 0) {
            std::lock_guard<std::mutex> lk(g_m);
            g_st.waiting = false;
            g_decision = DEC_NONE;
            return RES_DISCONNECT;
        }
        if (r > 0) {
            uint8_t type = 0;
            std::vector<uint8_t> payload;
            // 允许前手机上一般没有数据；如果正在发半截帧又卡住，5 秒后当作断线
            if (!read_frame(s, type, payload, 5000)) {
                std::lock_guard<std::mutex> lk(g_m);
                g_st.waiting = false;
                g_decision = DEC_NONE;
                return RES_DISCONNECT;
            }
            if (type == F_PING) {
                std::string sid;
                {
                    std::lock_guard<std::mutex> lk(g_m);
                    sid = g_st.session;
                }
                if (!send_frame(s, F_PONG, sid)) {
                    std::lock_guard<std::mutex> lk(g_m);
                    g_st.waiting = false;
                    g_decision = DEC_NONE;
                    return RES_DISCONNECT;
                }
            } else if (type == F_BYE) {
                std::lock_guard<std::mutex> lk(g_m);
                g_st.waiting = false;
                g_decision = DEC_NONE;
                return RES_DISCONNECT;
            }
            // 其他类型在允许前忽略
        }
    }
}

// ================================================================ 单个 TCP 连接

// 处理一个已经 accept 的连接，直到断开/被拒/超时/停止。返回是否已经通过 HELLO 通知过 UI
// （调用方据此决定关掉 socket 后要不要再 Post 一次 WM_KEYEDIT）。
bool serve_client(SOCKET s)
{
    BOOL nodelay = TRUE;
    ::setsockopt(s, IPPROTO_TCP, TCP_NODELAY, (const char *)&nodelay, sizeof nodelay);

    std::wstring device;
    bool badHello = false;
    if (!wait_hello(s, device, badHello)) {
        if (badHello && g_run.load()) report_error(L"手机的握手数据无法解析");
        drop_connection_state();
        return false;
    }
    if (!g_run.load()) {
        drop_connection_state();
        return false;
    }

    // 进入等待 UI 允许：每次新连接都把上一次的同步/板子状态清掉，但截图和键位先保留给 UI 看
    {
        std::lock_guard<std::mutex> lk(g_m);
        g_st.waiting = true;
        g_st.connected = false;
        g_st.phone = device;
        g_st.board = false;
        g_st.syncBusy = false;
        g_st.syncOk = false;
        g_st.syncText.clear();
        g_st.error.clear();
        g_decision = DEC_NONE;
        g_pending = Pending{};
        g_profileReady = false;
    }
    notify_ui();

    int d = wait_decision(s);
    if (d == DEC_ACCEPT) {
        if (!send_frame(s, F_ACCEPT, "{\"ok\":true}")) {
            drop_connection_state();
            return true;
        }
        {
            std::lock_guard<std::mutex> lk(g_m);
            g_st.connected = true;
            g_st.waiting = false;
        }
        notify_ui();
    } else if (d == DEC_REJECT) {
        send_frame(s, F_REJECT, "{\"error\":\"电脑拒绝连接\"}");
        drop_connection_state();
        return true;
    } else if (d == RES_TIMEOUT) {
        send_frame(s, F_REJECT, "{\"error\":\"电脑端等待超时\"}");
        drop_connection_state();
        return true;
    } else {
        // RES_DISCONNECT / RES_STOP：waiting 已经在 wait_decision 里复位
        drop_connection_state();
        return true;
    }

    // 已允许：循环收发。每轮先看有没有 UI 排队要发的 UPDATE，没有就等 100ms 看手机有没有发帧。
    while (g_run.load()) {
        std::string update;
        {
            std::lock_guard<std::mutex> lk(g_m);
            if (g_pending.has && !g_pending.sent) {
                g_pending.sent = true;
                update.swap(g_pending.json);        // 取出待发 JSON；挂起信息留着等 RESULT
            }
        }
        if (!update.empty()) {
            if (!send_frame(s, F_UPDATE, update)) break;
            continue;
        }

        int r = wait_readable(s, 100);
        if (r < 0) break;
        if (r == 0) continue;
        uint8_t type = 0;
        std::vector<uint8_t> payload;
        if (!read_frame(s, type, payload, 0)) break;    // 手机断开、半截帧或 stop

        if (type == F_PING) {
            std::string sid;
            {
                std::lock_guard<std::mutex> lk(g_m);
                sid = g_st.session;
            }
            if (!send_frame(s, F_PONG, sid)) break;
        } else if (type == F_PONG) {
            // 手机对电脑 PING 的回应；电脑不主动 PING，这里忽略
        } else if (type == F_PROFILE) {
            on_profile(payload);
        } else if (type == F_SHOT) {
            on_shot(std::move(payload));
        } else if (type == F_RESULT) {
            on_result(payload);
        } else if (type == F_BYE) {
            break;
        } else {
            // ACCEPT/REJECT/UPDATE/未知类型：手机不该发这些，忽略，保持连接
        }
    }

    drop_connection_state();
    return true;
}

// ================================================================ 网络线程

// UDP 发现：收到 "KMSCREEN1" 就按来源地址回电脑的 JSON（手机端 PcLink.discover 用 proto/port/name）。
void udp_loop()
{
    try {
        const std::string reply = "{\"proto\":1,\"port\":" + std::to_string(TCP_PORT) +
                                  ",\"name\":" + json_quote(utf8(APP_NAME)) + "}";
        for (;;) {
            if (!g_run.load()) break;
            SOCKET u = g_udp.load();
            if (u == INVALID_SOCKET) break;
            int r = wait_readable(u, 200);
            if (r < 0) {
                if (!g_run.load() || g_udp.load() == INVALID_SOCKET) break;
                std::this_thread::sleep_for(std::chrono::milliseconds(50));
                continue;
            }
            if (r == 0) continue;
            char buf[512];
            sockaddr_in from{};
            int fromlen = (int)sizeof from;
            int n = ::recvfrom(u, buf, (int)sizeof buf, 0, (sockaddr *)&from, &fromlen);
            if (n <= 0) {
                if (!g_run.load()) break;
                continue;
            }
            // 手机发的就是 9 字节 ASCII；不是发现包就忽略
            if (n == 9 && std::memcmp(buf, "KMSCREEN1", 9) == 0) {
                ::sendto(u, reply.data(), (int)reply.size(), 0, (const sockaddr *)&from, fromlen);
            }
        }
    } catch (...) {
        trace("keyedit: udp thread exception");
    }
}

// TCP 监听：accept 一个、处理完、再 accept。一次只服务一个连接（协议本来就是一对一）。
void tcp_loop()
{
    try {
        for (;;) {
            if (!g_run.load()) break;
            SOCKET ls = g_listen.load();
            if (ls == INVALID_SOCKET) break;
            int r = wait_readable(ls, 200);
            if (r < 0) {
                if (!g_run.load() || g_listen.load() == INVALID_SOCKET) break;
                std::this_thread::sleep_for(std::chrono::milliseconds(50));
                continue;
            }
            if (r == 0) continue;

            sockaddr_in from{};
            int fromlen = (int)sizeof from;
            SOCKET c = ::accept(ls, (sockaddr *)&from, &fromlen);
            if (c == INVALID_SOCKET) {
                if (!g_run.load()) break;
                std::this_thread::sleep_for(std::chrono::milliseconds(50));
                continue;
            }

            // 交给 stop() 能关闭的句柄；如果 stop 刚好已经关过，这里把新连接直接关掉
            SOCKET old = g_client.exchange(c);
            if (old != INVALID_SOCKET) ::closesocket(old);
            if (!g_run.load()) {
                close_current_client();
                break;
            }

            bool announced = false;
            try {
                announced = serve_client(c);
            } catch (...) {
                // 单个会话出错不能把监听线程带走；复位状态后继续 accept
                trace("keyedit: session exception");
                drop_connection_state();
                announced = true;
            }
            close_current_client();                 // 和 stop() 竞争时只有一边真正 close
            if (announced) notify_ui();             // 让 UI 把等待/连接状态刷新掉
        }
    } catch (...) {
        trace("keyedit: tcp thread exception");
    }
}

// accept()/reject() 共用：把 UI 的决定放进 g_decision，并叫醒 wait_decision()。
// 只有在确实有一个连接在等 UI 允许、而且还没有决定过时才算成功。
bool decide(int d)
{
    if (!g_run.load()) return false;
    {
        std::lock_guard<std::mutex> lk(g_m);
        if (!g_st.waiting || g_decision != DEC_NONE) return false;
        g_decision = d;
    }
    g_cv.notify_all();
    return true;
}

// start() 失败时的收尾：关 socket、join 已启动的线程、WSACleanup、写 error 并通知 UI。
// 调用时 g_life 必须已锁上。
void fail_start(const std::wstring &msg)
{
    g_run.store(false);
    close_sockets();
    if (g_udp_thread.joinable()) g_udp_thread.join();
    if (g_tcp_thread.joinable()) g_tcp_thread.join();
    if (g_wsa) {
        WSACleanup();
        g_wsa = false;
    }
    {
        std::lock_guard<std::mutex> lk(g_m);
        g_st.listening = false;
        g_st.waiting = false;
        g_st.connected = false;
        g_st.syncBusy = false;
        g_st.syncText.clear();
        g_decision = DEC_NONE;
        g_pending = Pending{};
        g_profileReady = false;
        g_st.error = msg;
    }
    trace("keyedit: start failed: %ls", msg.c_str());
    notify_ui();
}

} // namespace

// ================================================================ 公开接口

void start(HWND notify)
{
    std::lock_guard<std::mutex> life(g_life);
    if (g_active) {                             // 已经在监听：只更新通知窗口，不重新建 socket
        {
            std::lock_guard<std::mutex> lk(g_m);
            g_notify = notify;
        }
        notify_ui();
        return;
    }

    {
        std::lock_guard<std::mutex> lk(g_m);
        g_notify = notify;
        g_st.listening = false;
        g_st.waiting = false;
        g_st.connected = false;
        g_st.syncBusy = false;
        g_st.syncOk = false;
        g_st.syncText.clear();
        g_st.error.clear();
        g_st.board = false;
        g_st.phone.clear();
        g_decision = DEC_NONE;
        g_pending = Pending{};
        g_profileReady = false;
        // 保留上一次的 image/nodes/session/hash 等，方便 UI 在重新进入页面时还能看到最后一份内容
    }

    WSADATA wd{};
    int rc = WSAStartup(MAKEWORD(2, 2), &wd);
    if (rc != 0) {
        fail_start(L"无法启动网络组件（WSAStartup 失败，错误码 " + std::to_wstring(rc) + L"）");
        return;
    }
    g_wsa = true;

    // UDP 47820：接收手机发现广播
    SOCKET udp = ::socket(AF_INET, SOCK_DGRAM, IPPROTO_UDP);
    if (udp == INVALID_SOCKET) {
        fail_start(L"无法创建 UDP 套接字（错误码 " + std::to_wstring(WSAGetLastError()) + L"）");
        return;
    }
    g_udp.store(udp);
    sockaddr_in addr{};
    addr.sin_family = AF_INET;
    addr.sin_addr.s_addr = htonl(INADDR_ANY);
    addr.sin_port = htons((u_short)UDP_PORT);
    if (::bind(udp, (sockaddr *)&addr, (int)sizeof addr) == SOCKET_ERROR) {
        fail_start(L"监听 UDP 端口 47820 失败（可能被别的程序占用，错误码 " + std::to_wstring(WSAGetLastError()) + L"）");
        return;
    }

    // TCP 47821：手机连接传数据。SO_REUSEADDR 让页面关掉再打开时能立刻重新绑定（避免 TIME_WAIT 卡住）。
    SOCKET ls = ::socket(AF_INET, SOCK_STREAM, IPPROTO_TCP);
    if (ls == INVALID_SOCKET) {
        fail_start(L"无法创建 TCP 套接字（错误码 " + std::to_wstring(WSAGetLastError()) + L"）");
        return;
    }
    g_listen.store(ls);
    BOOL yes = TRUE;
    ::setsockopt(ls, SOL_SOCKET, SO_REUSEADDR, (const char *)&yes, sizeof yes);
    addr.sin_port = htons((u_short)TCP_PORT);
    if (::bind(ls, (sockaddr *)&addr, (int)sizeof addr) == SOCKET_ERROR) {
        fail_start(L"监听 TCP 端口 47821 失败（可能被别的程序占用，错误码 " + std::to_wstring(WSAGetLastError()) + L"）");
        return;
    }
    if (::listen(ls, 4) == SOCKET_ERROR) {
        fail_start(L"TCP 监听启动失败（错误码 " + std::to_wstring(WSAGetLastError()) + L"）");
        return;
    }

    g_run.store(true);
    try {
        g_udp_thread = std::thread(udp_loop);
        g_tcp_thread = std::thread(tcp_loop);
    } catch (...) {
        fail_start(L"无法启动网络线程");
        return;
    }

    {
        std::lock_guard<std::mutex> lk(g_m);
        g_st.listening = true;
    }
    g_active = true;
    notify_ui();
    trace("keyedit: listening on udp %d tcp %d", UDP_PORT, TCP_PORT);
}

void stop()
{
    std::lock_guard<std::mutex> life(g_life);
    if (!g_active) return;                      // 没启动 / 已停止 / start 失败过：直接返回，可重复调用

    g_active = false;
    g_run.store(false);                         // 先让线程知道自己该退出了
    g_cv.notify_all();                          // 叫醒正在等 UI 允许的网络线程

    {
        std::lock_guard<std::mutex> lk(g_m);
        g_st.listening = false;
        g_st.waiting = false;
        g_st.connected = false;
        bool wasBusy = g_st.syncBusy;
        g_st.syncBusy = false;
        if (wasBusy) {
            g_st.syncOk = false;
            g_st.syncText = L"手机已断开，同步没有完成";
        }
        g_decision = DEC_NONE;
        g_pending = Pending{};
        g_profileReady = false;
    }

    // 关掉 socket 解除 accept / recv / select 的阻塞，再 join。线程里每 100–200ms 也会自己看 g_run。
    close_sockets();
    if (g_udp_thread.joinable()) g_udp_thread.join();
    if (g_tcp_thread.joinable()) g_tcp_thread.join();
    close_sockets();                            // 线程刚 accept 出来但还没来得及交出的连接，这里再清一次

    {
        std::lock_guard<std::mutex> lk(g_m);
        g_st.listening = false;
        g_st.waiting = false;
        g_st.connected = false;
        g_st.syncBusy = false;
        g_decision = DEC_NONE;
        g_pending = Pending{};
        g_profileReady = false;
        g_notify = nullptr;                     // 线程都结束了，不再有 PostMessage
    }
    if (g_wsa) {
        WSACleanup();
        g_wsa = false;
    }
    trace("keyedit: stopped");
}

State snapshot()
{
    std::lock_guard<std::mutex> lk(g_m);
    return g_st;                                // State 的拷贝构造：image 只拷贝 shared_ptr
}

bool accept() { return decide(DEC_ACCEPT); }
bool reject() { return decide(DEC_REJECT); }

bool send_profile(const Profile &profile)
{
    if (!g_run.load()) return false;
    {
        std::lock_guard<std::mutex> lk(g_m);
        if (!g_st.connected || g_st.syncBusy || !g_profileReady) return false;
        Pending p;
        p.json = build_update_locked(profile, p);
        p.has = true;
        p.sent = false;
        g_pending = std::move(p);
        g_st.syncBusy = true;
        g_st.syncOk = false;
        g_st.syncText = L"正在同步到手机…";
    }
    notify_ui();
    return true;
}

// 旧接口保留给早期的电脑端界面：手机若支持 profile 字段，仍会收到完整的那一份。
bool send_update(const std::vector<Node> &nodes, float sensX, float sensY, float cursorSens)
{
    Profile p;
    {
        std::lock_guard<std::mutex> lk(g_m);
        p = static_cast<const Profile &>(g_st);
    }
    p.nodes = nodes;
    p.sensX = sensX;
    p.sensY = sensY;
    p.cursorSens = cursorSens;
    return send_profile(p);
}

bool listening()
{
    std::lock_guard<std::mutex> lk(g_m);
    return g_st.listening;
}

bool connected()
{
    std::lock_guard<std::mutex> lk(g_m);
    return g_st.connected;
}

} // namespace keyedit
