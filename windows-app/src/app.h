// CHY 键鼠映射 Windows 版：电脑读键盘滑鼠，经 USB 线（板子的 COM 口）送给 S3-B，由 S3-B 转成触控给手机。
// 送的是和 S3-A 一样的 kmlink 帧，板子不分来源。
#pragma once
#define WIN32_LEAN_AND_MEAN
#define NOMINMAX
#include <windows.h>
#include <d2d1_1.h>
#include <dwrite.h>
#include <stdint.h>
#include <math.h>
#include <algorithm>
#include <functional>
#include <string>
#include <vector>

#define APP_VERSION L"1.4.2"
#define APP_BUILD 10402             // 主×10000＋次×100＋修，和伺服器 update.json 的 code、min 比
#define NEED_FW 2026121402          // 这版程式需要的 S3-B 固件（touch-side/main/version.h 的 FW_BUILD）
#define APP_NOTICE L"本软件仅供学习"

// 显示名称（只改显示用的名称；CHY-keymapper 等内部识别码、注册表与协定保持不变）
#define APP_NAME L"延迟键鼠映射"

// 私人分支的发布通道：GitHub Releases 的 latest/download。发布前把 OWNER／REPO 换成自己的。
#define GITHUB_OWNER L"2239907681"
#define GITHUB_REPO L"-"
#define RELEASE_PATH L"/" GITHUB_OWNER L"/" GITHUB_REPO L"/releases/latest/download/"
#define RELEASE_URL L"https://github.com" RELEASE_PATH

// 启动和错误记录，写在 %TEMP%\keymapper-pc.log（main.cpp）
void trace(const char *fmt, ...);

// ================================================================ io.cpp：连线与键鼠接管

struct PortInfo {
    std::wstring name, desc;        // COM5、装置名称
    bool likely;                    // CH34x 或 Espressif 的 USB 串口，自动寻找时先试
    bool rom = false;               // ESP32-S3 下载模式的 USB-Serial-JTAG（303A:1001）
};
std::vector<PortInfo> list_ports();

struct BoardStatus {
    bool board = false;             // 收到板子的状态行（新版 S3-B 韧体每 0.5 秒一行）
    bool open = false;              // 串口开著（旧版韧体没有状态行，但仍可送键鼠）
    bool phone = false;             // 手机已把板子当 USB 装置接上
    bool app = false;               // 手机上的悬浮球在线
    int src = -1;                   // 板子目前用的输入：0 = S3-A，1 = 电脑，-1 = 都没有
    unsigned flags = 0;
    int ios = -1;                   // 板子的输出模式：0 Android、1 iPhone／iPad、-1 = 不知道（旧版韧体不回报）
    int fw = 0;                     // 板子的固件版本（年月日＋当天第几版），0 = 旧固件不会回报
    std::wstring port;
};

namespace io {
void start(HWND notify);            // 启动输入执行绪和连线执行绪
void stop();
void begin_capture();               // 开始把键鼠送给手机（UI 执行绪呼叫，先把游标锁好）
void end_capture();                 // 结束：送出「全部放开」
bool capturing();
void set_port(const std::wstring &p);   // L"" = 自动
void request_mode(bool ios);        // 要板子换输出模式（板子存好后重新开机，约 2 秒）
void pause(bool on);                // 烧录时让出串口：on = 关掉串口、不再自动连线（等到真的关掉才回来）
void set_scale(float s);            // 滑鼠倍率
void set_block_system(bool b);      // 接管时挡住 Win 键、Alt+Tab
void set_stop_key(unsigned mods, unsigned vk);   // 结束接管的组合键：mods 是 MOD_CONTROL／MOD_ALT／MOD_SHIFT／MOD_WIN，vk 是 VK_*
BoardStatus status();
void rates(int *mouse_hz, int *frames_per_s);
uint8_t hid_code(unsigned vk, unsigned scan, bool extended);   // Windows 键 → HID usage（按键编辑器绑定用）
}

#define WM_IO_STATUS (WM_APP + 1)   // 连线状态变了
#define WM_IO_STOP   (WM_APP + 2)   // 在接管中按了结束接管的组合键
#define WM_FLASH     (WM_APP + 3)   // 烧录进度或固件清单变了

// ================================================================ flash.cpp：烧录

namespace flash {
enum { IDLE, RUNNING, DONE, FAILED };
enum { AUTO, UPDATE, FULL };        // 自动判断、只更新程式（保留键位）、全量（清空）
const int STEPS = 6;
extern const wchar_t *STEP_NAMES[STEPS];

struct Firmware {
    std::string id, path, sha256;
    std::wstring name, version;
    int size = 0, offset = 0;
    bool board_b = false;
};

struct State {
    int state = IDLE, step = 0;
    float fraction = 0;
    bool indeterminate = false;
    std::wstring title, detail;
};

void load_list(HWND notify, bool force);    // 背景下载 manifest.json
bool loading();
std::wstring list_error();
bool firmware(bool board_b, Firmware *out);
// port = 要烧的 COM 口；rom_port = 那是已经在下载模式的 USB 口（303A:1001）
void start(HWND notify, const Firmware &fw, bool target_b, int mode, const std::wstring &port, bool rom_port);
State state();
float overall(const State &s);              // 0–1，各步骤加权
void reset();                               // 完成／失败后回到平常
}

// ================================================================ update.cpp：程式更新

#define WM_UPDATE    (WM_APP + 4)   // 更新的状态变了

namespace update {
enum { IDLE, LOADING, FAILED, RESTART };    // RESTART = 已经换成新版，等主视窗重新打开
struct State {
    int state = IDLE;
    float fraction = 0;
    bool available = false, forced = false, checking = false, check_failed = false;
    bool quark = false;                     // 有夸克网盘可以下载
    std::wstring version, notes, error;
};
bool after_restart(const wchar_t *cmd);     // 程式一开始：刚换成新版就等旧的程式放手。回传 true = 新版打不开，刚换回这一版
void start(HWND notify);                    // 读上次存的清单，再问伺服器
void check(bool now = false);               // now = 使用者自己按的
void tick();                                // 定时呼叫：读到过就每 6 小时、没读到就每分钟再问一次；新版跑起来后告诉旧的程式、删掉旧档
void download();                            // 下载、核对、换掉自己
bool relaunch();                            // 打开新的程式；成功后这一个要关视窗，最后呼叫 watch
void watch();                               // 程式要结束时：等新版真的跑起来，跑不起来就换回旧版再打开
void revert();
State state();
std::wstring url();                         // 自己下载的网址：夸克网盘，没有就是伺服器上的档案
std::wstring url_code();                    // 夸克的提取码，可能是空的
int want_fw();                              // S3-B 应该有的固件版本：这版程式需要的、伺服器上最新的，取新的那个
}

// ================================================================ gfx.cpp：弹簧、玻璃、文字、图示

struct Spring { float x = 0, v = 0; };
// liquid-glass physics.ts 的 stepSpring（解析解）。omega = 速度，zeta = 阻尼比。回传是否还在动。
bool spring_step(Spring &s, float target, float omega, float zeta, float dt);
const float PRESS_W = 16, PRESS_Z = .6f;
inline float lerpf(float a, float b, float t) { return a + (b - a) * t; }
inline float sat(float v) { return v < 0 ? 0 : v > 1 ? 1 : v; }
inline float clampf(float v, float lo, float hi) { return v < lo ? lo : v > hi ? hi : v; }
inline float smooth(float a, float b, float v) { float t = sat((v - a) / (b - a)); return t * t * (3 - 2 * t); }
uint32_t mix_argb(uint32_t a, uint32_t b, float t);

// 一片透镜此刻的样子（像素）。和 APP 的 Liquid.Lens 一样。
struct Lens {
    float cx = 0, cy = 0, hx = 0, hy = 0, radius = 0, bevel = 0, refract = 0, mag = 0, disp = 0, frost = 1;
    float rim = 0, inner = 0, topRefl = 0, caustic = 0, shadow = 0, shadowSoft = 0, shadowOff = 0;
    float stretchX = 1, stretchY = 1;
    float clipTop = 0;              // 视窗座标：这条线以上不画（标题列）
    uint32_t frostCenter = 0xFFFFFFFF, frostEdge = 0xFFE9EBEF;
};
// pressedLens：从平常的小胶囊（rw × rh）变成按住的大透镜（lw × lh）
void lens_press(Lens &L, float press, float rw, float rh, float lw, float lh, float frostAtRest, float u, float k);

struct Palette {
    bool dark;
    uint32_t bg, card, cell2, text, sub, ter, line, fill, accent, good, warn, danger, track, rowPress;
    static Palette make(bool dark);
};

enum Icon { IC_KEYBOARD, IC_CHIP, IC_PHONE, IC_PC, IC_GEAR, IC_WAVE, IC_CURSOR, IC_SHIELD, IC_LINK,
            IC_BOLT, IC_CLOUD, IC_LAYERS, IC_MINUS, IC_CLOSE, IC_CHEVRON, IC_CHECK, IC_PLUG, IC_COUNT };
enum Align { LEFT, CENTER, RIGHT };

struct Gfx {
    float dp = 1;
    Palette pal = Palette::make(false);
    ID2D1Factory1 *factory = nullptr;
    ID2D1DeviceContext *dc = nullptr;
    IDWriteFactory *dw = nullptr;
    ID2D1SolidColorBrush *solid = nullptr;
    ID2D1StrokeStyle *round = nullptr;              // 圆头圆角的线
    std::vector<Lens> lenses;                       // 这一帧要画的玻璃，画完底再一起画
    std::vector<std::function<void()>> overs;       // 画在玻璃上面的东西（圆钮上的记号等）
    float oy = 0;                                   // 卷动：内容座标 → 视窗座标的位移
    float ox = 0;                                   // 换页时整页的水平位移（D2D 用变换，玻璃加在 cx 上）
    float clip_top = 0;                             // 这一页的内容不画到标题列上

    void init(ID2D1Factory1 *f, IDWriteFactory *w);
    void begin(ID2D1DeviceContext *c);              // 每一帧开始画底时
    ID2D1SolidColorBrush *brush(uint32_t argb);
    void fill_round(float l, float t, float r, float b, float rad, uint32_t c);
    void fill_round4(float l, float t, float r, float b, float tl, float bl, uint32_t c);   // 上下两组圆角不同
    void fill_circle(float cx, float cy, float r, uint32_t c);
    void line(float x0, float y0, float x1, float y1, float w, uint32_t c, bool dashed = false);
    // 文字：cy 是这一行的垂直中线
    void text(const std::wstring &s, float x, float cy, float size, uint32_t c, int weight = 400, Align a = LEFT, ID2D1Brush *b = nullptr);
    float text_width(const std::wstring &s, float size, int weight = 400);
    // 会换行的段落，回传高度
    float para(const std::wstring &s, float x, float top, float width, float size, uint32_t c, bool draw = true);
    void icon(Icon id, float cx, float cy, float size, uint32_t c, float stroke = 1.7f);
    void glass(const Lens &L) { Lens l = L; l.cx += ox; l.cy += oy; l.clipTop = clip_top; lenses.push_back(l); }
	// 玻璃上面的东西：记下此刻的卷动、换页位移和裁切，画的时候还原
    void over(std::function<void()> f) {
        float o = oy, x = ox, c = clip_top;
        overs.push_back([this, f, o, x, c]() {
            float keep = oy;
            oy = o;
            dc->PushAxisAlignedClip(D2D1::RectF(-1e5f, c, 1e5f, 1e5f), D2D1_ANTIALIAS_MODE_ALIASED);
            dc->SetTransform(D2D1::Matrix3x2F::Translation(x, 0));
            f();
            dc->SetTransform(D2D1::Matrix3x2F::Identity());
            dc->PopAxisAlignedClip();
            oy = keep;
        });
    }
    IDWriteTextFormat *format(float size, int weight);
	ID2D1PathGeometry *geometry();                  // 新的空路径，呼叫者 Release
};

// 解码手机传来的 PNG/JPEG 截图成 D2D 点阵图；失败回传 null。
ID2D1Bitmap *decode_image(ID2D1DeviceContext *dc, const std::vector<uint8_t> &data);

// ================================================================ widgets.cpp：液态玻璃控件

struct Widget {
    D2D1_RECT_F r{};                // 版面位置（内容座标，像素）
    bool enabled = true;
    virtual ~Widget() {}
    virtual float width(Gfx &g) { return 0; }          // 固定宽度的控件（开关、分段选择）；0 = 填满
    virtual float height(Gfx &g, float width) = 0;
    virtual bool advance(float dt) { return false; }    // 回传是否还在动
    virtual void paint(Gfx &g) = 0;
    virtual bool down(float x, float y, long t) { return false; }   // 回传是否接手这次拖动
    virtual void move(float x, float y, long t) {}
    virtual void up(float x, float y, long t) {}
    virtual void cancel() {}
    virtual void wheel(float delta) {}
};

Widget *make_switch(bool on, std::function<void(bool)> changed);
Widget *make_slider(int steps, int value, std::function<void(int)> live, std::function<void()> done);
Widget *make_tabs(std::vector<std::wstring> names, int selected, std::function<void(int)> pick);
void tabs_set(Widget *w, std::vector<std::wstring> names, int selected);

struct Slide : Widget {
    std::function<void(Slide *)> confirm;   // 滑到底
    std::function<void()> stop;             // 完成后点勾
    std::function<void()> changed;          // 状态变了
    virtual void success() = 0;             // 外面的动作完成：圆钮变成勾
    virtual void unlock() = 0;              // 回到平常
    virtual bool done() = 0;
    virtual void slide_to_end() = 0;        // 快捷键：自己滑到底
    virtual void set_labels(const std::wstring &label, const std::wstring &pending, const std::wstring &ok) = 0;
};
Slide *make_slide(const std::wstring &label, const std::wstring &pending, const std::wstring &ok, bool done);
