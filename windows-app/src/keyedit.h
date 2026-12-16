// 手机局域网同步（截图 + 键位）的电脑端接口。
//
// 手机先用 UDP 47820 广播发现电脑，再连 TCP 47821：HELLO 后等电脑允许，再发
// PROFILE（当前游戏键位）和 SHOT（系统截图）。电脑改完键位后用 UPDATE 发回，手机回 RESULT。
// 网络线程只通过 PostMessage(notify, WM_KEYEDIT, 0, 0) 通知 UI，状态统一放在 State 里，
// UI 用 keyedit::snapshot() 取一份线程安全的拷贝。
#pragma once

#include "app.h"
#include <memory>
#include <string>
#include <vector>

#ifndef WM_KEYEDIT
#define WM_KEYEDIT (WM_APP + 5)
#endif

namespace keyedit {

enum Type { HOLD = 1, TOGGLE = 2, SWIPE = 3, MENU = 4, BAG = 5 };
enum Mode { MODE_HOLD = 0, MODE_TAP_PRESS = 1, MODE_REPEAT = 2, MODE_TAP_RELEASE = 3 };
constexpr int MAX_NODES = 40;

// 一个键位。x/y 是第一个点，x2/y2 是滑动/背包的第二个点（0–1，相对屏幕短边/宽高的约定和手机一致）。
struct Node {
    int type = HOLD, code = 0;
    float x = .5f, y = .5f, x2 = .6f, y2 = .5f, menuR = .2f, menuSens = 1.f, size = .054f;
    int mode = MODE_HOLD, holdMs = 0, repeatMs = 100, radius = 5;
    bool bagHold = false, stopRun = false;
    std::wstring label;             // 按键显示名（手机在 PROFILE 的 labels 里按节点顺序一起发来）
};

// 一份可编辑的游戏键位，字段和手机 Profile.Node/Store.toJson 对应。
// 电脑端用它作为编辑模型；send_profile() 会把它整份写回手机。
struct Profile {
    std::wstring gameName;
    int profileRotation = 1, profileW = 2400, profileH = 1080;
    int toggleCode = 0x35;
    bool cursorHold = false;
    float cursorX = .5f, cursorY = .5f, cursorSens = 1.f;
    int sprintAngle = 45;
    bool joyOn = true, lookOn = true;
    int joyCodes[4] = {0x1A, 0x04, 0x16, 0x07};
    float joyX = .17f, joyY = .72f, joyR = .14f;
    bool sprintOn = false;
    float sprintReach = 2.8f, sprintSize = 0.f;
    bool sprintToggle = false;
    bool joyRangeOn = false;
    float joyRangeX = .04f, joyRangeY = .38f, joyRangeW = .3f, joyRangeH = .58f;
    float lookX = .48f, lookY = .12f, lookW = .34f, lookH = .62f;
    float sensX = 1.f, sensY = 1.f;
    int lookMode = 0, touchMs = 0;
    std::vector<Node> nodes;
};

// 当前服务和连接的状态。snapshot() 会在锁内整体拷贝，image 只拷贝 shared_ptr，指向的图片数据不会被改写。
struct State : Profile {
    bool listening = false, waiting = false, connected = false;
    std::wstring phone, error, syncText;            // 手机名、错误、同步提示
    bool syncBusy = false, syncOk = false;          // 是否有同步请求在等 RESULT、上一次是否成功
    bool board = false;                             // 手机回传：这次修改有没有写进板子
    std::string session, hash, mime;                // 手机会话、当前键位内容哈希、截图 MIME
    int game = 0;
    int imageW = 0, imageH = 0, screenW = 0, screenH = 0, rotation = 0, density = 0;
    std::shared_ptr<std::vector<uint8_t>> image;    // 手机发来的截图原始字节（PNG/JPEG）
    int imageRev = 0, profileRev = 0;               // 每收到一份 SHOT / PROFILE 就加一，UI 用来判断有没有新数据
};

// 开始监听 UDP 47820 + TCP 47821。失败时 listening 保持 false，并把原因写进 error。
// notify 必须是一个有效的窗口句柄（通常就是主窗口）；start 可以在同一页面反复调用。
void start(HWND notify);

// 关闭监听和当前连接，结束线程。可以重复调用；返回时 waiting/connected/listening 都是 false。
void stop();

// 线程安全地拷贝当前状态。
State snapshot();

// 允许 / 拒绝当前 waiting 的手机。没有等待中的连接或已经决定过时返回 false。
bool accept();
bool reject();

// 把 UI 编辑后的节点位置/菜单灵敏度和游戏级灵敏度发给手机（UPDATE）。字段：session、hash（当前 State.hash）、
// game、name、sensX、sensY、cursorSens、nodes（每项只有 x/y/x2/y2/menuSens）。
// 成功进入发送队列返回 true；未连接、当前手机还没发来可用的 PROFILE、或已有同步请求时返回 false。
bool send_update(const std::vector<Node> &nodes, float sensX, float sensY, float cursorSens);

// 把完整的一份游戏键位写回手机（UPDATE 里附 profile）。手机校验会话/哈希/当前游戏后整份保存，
// 再用现有 USB 通道写进 S3-B。返回 true 表示已排队，之后等 RESULT。
bool send_profile(const Profile &profile);

// 方便 UI 轮询的两个快捷查询（等价于 snapshot().listening / snapshot().connected）。
bool listening();
bool connected();

} // namespace keyedit
