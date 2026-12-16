// 视窗、绘图和版面。
//
// 每一帧分三步：
//   1. Direct2D 把整个画面（底、卡片、文字、控件的轨道）画到一张贴图；
//   2. Direct3D 把这张贴图拷到萤幕，再用像素著色器画每一片玻璃：读贴图算折射、色散、雾面、亮边（APP 的 AGSL 照搬成 HLSL）；
//   3. Direct2D 在玻璃上面画圆钮的记号、雾面胶囊上的字。
// 著色器在执行时用系统的 d3dcompiler_47.dll 编译，失败时改画简化版（雾面加亮边）。
#include "app.h"
#include "keyedit.h"
#include <d3d11.h>
#include <dxgi1_2.h>
#include <dwmapi.h>
#include <shellapi.h>
#include <dbt.h>
#include <windowsx.h>
#include <stdarg.h>

#ifndef D3DCOMPILE_OPTIMIZATION_LEVEL3
#define D3DCOMPILE_OPTIMIZATION_LEVEL3 (1 << 15)
#endif

// ================================================================ 记录

static wchar_t log_path[MAX_PATH];

void trace(const char *f, ...)
{
    if (!log_path[0]) return;
    char buf[1024];
    SYSTEMTIME t;
    GetLocalTime(&t);
    int n = snprintf(buf, sizeof buf, "%02d:%02d:%02d.%03d ", t.wHour, t.wMinute, t.wSecond, t.wMilliseconds);
    va_list a;
    va_start(a, f);
    n += vsnprintf(buf + n, sizeof buf - n - 2, f, a);
    va_end(a);
    if (n > (int)sizeof buf - 2) n = sizeof buf - 2;
    buf[n++] = '\r';
    buf[n++] = '\n';
    HANDLE h = CreateFileW(log_path, FILE_APPEND_DATA, FILE_SHARE_READ | FILE_SHARE_WRITE, nullptr, OPEN_ALWAYS, 0, nullptr);
    if (h == INVALID_HANDLE_VALUE) return;
    DWORD w;
    WriteFile(h, buf, n, &w, nullptr);
    CloseHandle(h);
}

static LONG WINAPI crashed(EXCEPTION_POINTERS *e)
{
    HMODULE base = GetModuleHandleW(nullptr);
    void *at = e->ExceptionRecord->ExceptionAddress;
    trace("当机：例外 0x%08lX，位置 %p（程式内偏移 0x%llX）", e->ExceptionRecord->ExceptionCode, at,
          (unsigned long long)((char *)at - (char *)base));
    wchar_t msg[512];
    _snwprintf(msg, 511, L"程式发生错误（0x%08lX），即将关闭。\n\n请把这个档案传给开发者：\n%ls", e->ExceptionRecord->ExceptionCode, log_path);
    msg[511] = 0;
    MessageBoxW(nullptr, msg, APP_NAME, MB_ICONERROR);
    return EXCEPTION_EXECUTE_HANDLER;
}

// ================================================================ 玻璃著色器

static const char GLASS_HLSL[] = R"(
cbuffer L : register(b0) {
  float4 bounds; float2 view; float2 center; float2 hs; float2 stretch;
  float radius; float bevel; float bendPx; float disp;
  float mag; float frost; float rim; float inner;
  float topRefl; float caustic; float px; float shadow;
  float shadowSoft; float shadowOff; float pad0; float pad1;
  float4 fc; float4 fe;
};
Texture2D scene : register(t0);
SamplerState sm : register(s0);
struct V { float4 pos : SV_Position; float2 p : TEXCOORD0; };
V vs(uint id : SV_VertexID) {
  float2 uv = float2(id & 1, id >> 1);
  V o; o.p = lerp(bounds.xy, bounds.zw, uv);
  o.pos = float4(o.p.x / view.x * 2 - 1, 1 - o.p.y / view.y * 2, 0, 1);
  return o;
}
float box(float2 q, float2 h, float r) { float2 a = abs(q) - h + r; return length(max(a, 0)) + min(max(a.x, a.y), 0) - r; }
float ss(float a, float b, float x) { float t = saturate((x - a) / (b - a)); return t * t * (3 - 2 * t); }
float3 gam(float3 v) { return pow(saturate(v), 0.4545); }
float4 src(float2 local) { return scene.SampleLevel(sm, (center - hs + local) / view, 0); }
float4 ps(V i) : SV_Target {
  float2 q = (i.p - center) / stretch;
  float d = box(q, hs, radius);
  float2 dir = normalize(float2(box(q + float2(1, 0), hs, radius) - d, box(q + float2(0, 1), hs, radius) - d) + 1e-5);
  float bv = max(bevel, 1);
  float t = pow(saturate(-d / bv), 0.7142857);
  float depth = saturate(1 - sqrt(max(0, 1 - (1 - t) * (1 - t))));
  float edge = 1 - ss(0, bv * 0.35, -d);
  float2 base = hs + q * (1 - mag);
  float2 refr = -dir * bendPx * pow(edge, 1.6);
  float k = disp * 0.35;
  float4 g = src(base + refr);
  float3 c = float3(src(base + refr * (1 + k)).r, g.g, src(base + refr * (1 - k)).b);
  float a = g.a;
  c = lerp(c, lerp(fc.rgb, fe.rgb, pow(depth, 1.6)), frost); a = lerp(a, 1, frost);
  float nx = q.x / hs.x, ny = q.y / hs.y;
  c *= gam(float3(1, 1, 1) - float3(1, 1, 0.72) * (ss(0.75, -0.05, ny) * (1 - nx * 0.12) * topRefl * 0.6 + topRefl * 0.066));
  float up = saturate(-dir.y), left = saturate(-dir.x), right = saturate(dir.x), down = saturate(dir.y);
  c *= gam((1 - ss(-bv * 0.19, -bv * 0.024, d) * (up + left * 0.6 + right * 0.3 + down * 0.15) * inner * 2.2).xxx);
  c *= gam((1 - ss(-bv * 0.73, -bv * 0.13, d) * left * inner * 2).xxx);
  float e = (d + bv * 0.45) / (bv * 0.26);
  c *= gam((1 - exp(-e * e) * (right * 0.9 + up * 0.5 + left * 0.4 + down * 0.3) * inner * 1.5).xxx);
  float3 rc = lerp(float3(1, 1, 1), lerp(float3(0.82, 0.9, 1.08), float3(1.2, 0.95, 0.78), ss(0.1, -0.5, nx)), down * 0.6);
  rc = lerp(rc, float3(0.12, 0.6, 1.2), left * 0.85);
  float rw = max(px * 1.1, 1); float yy = q.y / (30 * px);
  float light = right * right * exp(-yy * yy) * 0.9 + down * down * 0.2 + left * left * 0.55 + up * up * 0.45;
  float3 add = rc * ss(rw * 1.6, 0, abs(d + rw * 1.8)) * light * rim + float3(1, 0.92, 0.86) * ss(0.72, 0.98, depth) * down * caustic;
  c += add; a = saturate(a + max(add.r, max(add.g, add.b)));
  float cover = saturate(0.5 - d);
  float4 lens = float4(min(c, a.xxx) * cover, a * cover);
  float sd = box(i.p - center - float2(0, shadowOff * 0.4), hs * stretch, radius);
  float soft = max(shadowSoft * 0.5, 1);
  float sh = shadow * (1 - ss(-soft, soft, sd));
  return lens + float4(0, 0, 0, sh) * (1 - lens.a);
}
)";

struct LensCB {
    float bounds[4], view[2], center[2], hs[2], stretch[2];
    float radius, bevel, bendPx, disp, mag, frost, rim, inner, topRefl, caustic, px, shadow, shadowSoft, shadowOff, pad0, pad1;
    float fc[4], fe[4];
};

typedef HRESULT(WINAPI *CompileFn)(LPCVOID, SIZE_T, LPCSTR, const D3D_SHADER_MACRO *, ID3DInclude *, LPCSTR, LPCSTR, UINT, UINT, ID3DBlob **, ID3DBlob **);

// ================================================================ 视窗和绘图资源

static HWND hwnd;
static float dp = 1;
static ID3D11Device *dev;
static ID3D11DeviceContext *ctx;
static IDXGISwapChain1 *swap;
static ID2D1Factory1 *d2f;
static ID2D1Device *d2dev;
static ID2D1DeviceContext *dc;
static IDWriteFactory *dwf;
static ID3D11Texture2D *scene_tex;
static ID3D11ShaderResourceView *scene_srv;
static ID2D1Bitmap1 *scene_bmp, *back_bmp;
static ID3D11Texture2D *back_tex;
static ID3D11RenderTargetView *back_rtv;
static ID3D11VertexShader *vs;
static ID3D11PixelShader *ps;
static ID3D11Buffer *cb;
static ID3D11BlendState *blend;
static ID3D11SamplerState *sampler;
static ID3D11RasterizerState *raster;
static int W, H;
static Gfx g;

static void release_targets()
{
    if (dc) dc->SetTarget(nullptr);
    if (ctx) ctx->OMSetRenderTargets(0, nullptr, nullptr);
    for (IUnknown **p : {(IUnknown **)&scene_bmp, (IUnknown **)&back_bmp, (IUnknown **)&scene_srv, (IUnknown **)&scene_tex,
                         (IUnknown **)&back_rtv, (IUnknown **)&back_tex})
        if (*p) { (*p)->Release(); *p = nullptr; }
}

static void make_targets()
{
    release_targets();
    swap->GetBuffer(0, __uuidof(ID3D11Texture2D), (void **)&back_tex);
    dev->CreateRenderTargetView(back_tex, nullptr, &back_rtv);
    D3D11_TEXTURE2D_DESC td = {};
    td.Width = W;
    td.Height = H;
    td.MipLevels = td.ArraySize = 1;
    td.Format = DXGI_FORMAT_B8G8R8A8_UNORM;
    td.SampleDesc.Count = 1;
    td.BindFlags = D3D11_BIND_RENDER_TARGET | D3D11_BIND_SHADER_RESOURCE;
    dev->CreateTexture2D(&td, nullptr, &scene_tex);
    dev->CreateShaderResourceView(scene_tex, nullptr, &scene_srv);
    D2D1_BITMAP_PROPERTIES1 bp = D2D1::BitmapProperties1(D2D1_BITMAP_OPTIONS_TARGET, D2D1::PixelFormat(DXGI_FORMAT_B8G8R8A8_UNORM, D2D1_ALPHA_MODE_PREMULTIPLIED));
    IDXGISurface *s;
    scene_tex->QueryInterface(__uuidof(IDXGISurface), (void **)&s);
    dc->CreateBitmapFromDxgiSurface(s, &bp, &scene_bmp);
    s->Release();
    bp.bitmapOptions = D2D1_BITMAP_OPTIONS_TARGET | D2D1_BITMAP_OPTIONS_CANNOT_DRAW;
    back_tex->QueryInterface(__uuidof(IDXGISurface), (void **)&s);
    dc->CreateBitmapFromDxgiSurface(s, &bp, &back_bmp);
    s->Release();
}

static bool init_gpu()
{
    UINT flags = D3D11_CREATE_DEVICE_BGRA_SUPPORT;
    D3D_FEATURE_LEVEL levels[] = {D3D_FEATURE_LEVEL_11_0, D3D_FEATURE_LEVEL_10_1, D3D_FEATURE_LEVEL_10_0};
    HRESULT hr = D3D11CreateDevice(nullptr, D3D_DRIVER_TYPE_HARDWARE, nullptr, flags, levels, 3, D3D11_SDK_VERSION, &dev, nullptr, &ctx);
    if (FAILED(hr)) hr = D3D11CreateDevice(nullptr, D3D_DRIVER_TYPE_WARP, nullptr, flags, levels, 3, D3D11_SDK_VERSION, &dev, nullptr, &ctx);
    if (FAILED(hr)) return false;
    IDXGIDevice *xd;
    dev->QueryInterface(__uuidof(IDXGIDevice), (void **)&xd);
    IDXGIAdapter *ad;
    xd->GetAdapter(&ad);
    IDXGIFactory2 *xf;
    ad->GetParent(__uuidof(IDXGIFactory2), (void **)&xf);
    DXGI_SWAP_CHAIN_DESC1 sd = {};
    sd.Format = DXGI_FORMAT_B8G8R8A8_UNORM;
    sd.SampleDesc.Count = 1;
    sd.BufferUsage = DXGI_USAGE_RENDER_TARGET_OUTPUT;
    sd.BufferCount = 2;
    sd.SwapEffect = DXGI_SWAP_EFFECT_FLIP_DISCARD;
    hr = xf->CreateSwapChainForHwnd(dev, hwnd, &sd, nullptr, nullptr, &swap);
    if (FAILED(hr)) { sd.SwapEffect = DXGI_SWAP_EFFECT_FLIP_SEQUENTIAL; hr = xf->CreateSwapChainForHwnd(dev, hwnd, &sd, nullptr, nullptr, &swap); }
    xf->MakeWindowAssociation(hwnd, DXGI_MWA_NO_ALT_ENTER);
    xf->Release();
    ad->Release();
    if (FAILED(hr)) { xd->Release(); return false; }
    D2D1_FACTORY_OPTIONS fo = {};
    D2D1CreateFactory(D2D1_FACTORY_TYPE_SINGLE_THREADED, __uuidof(ID2D1Factory1), &fo, (void **)&d2f);
    d2f->CreateDevice(xd, &d2dev);
    xd->Release();
    d2dev->CreateDeviceContext(D2D1_DEVICE_CONTEXT_OPTIONS_NONE, &dc);
    dc->SetTextAntialiasMode(D2D1_TEXT_ANTIALIAS_MODE_GRAYSCALE);
    DWriteCreateFactory(DWRITE_FACTORY_TYPE_SHARED, __uuidof(IDWriteFactory), (IUnknown **)&dwf);
    g.init(d2f, dwf);

    // 玻璃著色器
    HMODULE m = LoadLibraryW(L"d3dcompiler_47.dll");
    CompileFn compile = m ? (CompileFn)GetProcAddress(m, "D3DCompile") : nullptr;
    if (compile) {
        ID3DBlob *vb = nullptr, *pb = nullptr, *err = nullptr;
        UINT opt = D3DCOMPILE_OPTIMIZATION_LEVEL3;
        if (SUCCEEDED(compile(GLASS_HLSL, sizeof GLASS_HLSL - 1, "glass", nullptr, nullptr, "vs", "vs_4_0", opt, 0, &vb, &err)) &&
            SUCCEEDED(compile(GLASS_HLSL, sizeof GLASS_HLSL - 1, "glass", nullptr, nullptr, "ps", "ps_4_0", opt, 0, &pb, &err))) {
            dev->CreateVertexShader(vb->GetBufferPointer(), vb->GetBufferSize(), nullptr, &vs);
            dev->CreatePixelShader(pb->GetBufferPointer(), pb->GetBufferSize(), nullptr, &ps);
        } else if (err) {
            trace("玻璃著色器编译失败：%.*s", (int)err->GetBufferSize(), (const char *)err->GetBufferPointer());
        }
        for (ID3DBlob *b : {vb, pb, err}) if (b) b->Release();
    } else {
        trace("找不到 d3dcompiler_47.dll，玻璃改用简化画法");
    }
    D3D11_BUFFER_DESC bd = {sizeof(LensCB), D3D11_USAGE_DEFAULT, D3D11_BIND_CONSTANT_BUFFER, 0, 0, 0};
    dev->CreateBuffer(&bd, nullptr, &cb);
    D3D11_BLEND_DESC bl = {};
    bl.RenderTarget[0].BlendEnable = TRUE;
    bl.RenderTarget[0].SrcBlend = bl.RenderTarget[0].SrcBlendAlpha = D3D11_BLEND_ONE;
    bl.RenderTarget[0].DestBlend = bl.RenderTarget[0].DestBlendAlpha = D3D11_BLEND_INV_SRC_ALPHA;
    bl.RenderTarget[0].BlendOp = bl.RenderTarget[0].BlendOpAlpha = D3D11_BLEND_OP_ADD;
    bl.RenderTarget[0].RenderTargetWriteMask = D3D11_COLOR_WRITE_ENABLE_ALL;
    dev->CreateBlendState(&bl, &blend);
    D3D11_SAMPLER_DESC sa = {};
    sa.Filter = D3D11_FILTER_MIN_MAG_MIP_LINEAR;
    sa.AddressU = sa.AddressV = sa.AddressW = D3D11_TEXTURE_ADDRESS_CLAMP;
    sa.MaxLOD = D3D11_FLOAT32_MAX;
    dev->CreateSamplerState(&sa, &sampler);
    D3D11_RASTERIZER_DESC rd = {};
    rd.FillMode = D3D11_FILL_SOLID;
    rd.CullMode = D3D11_CULL_NONE;
    rd.ScissorEnable = TRUE;                     // 每片玻璃各自裁掉标题列以上
    dev->CreateRasterizerState(&rd, &raster);
    return true;
}

static void draw_lenses()
{
    if (g.lenses.empty() || !vs || !ps) return;
    D3D11_VIEWPORT vp = {0, 0, (float)W, (float)H, 0, 1};
    ctx->OMSetRenderTargets(1, &back_rtv, nullptr);
    ctx->RSSetViewports(1, &vp);
    ctx->RSSetState(raster);
    float factor[4] = {};
    ctx->OMSetBlendState(blend, factor, 0xFFFFFFFF);
    ctx->IASetInputLayout(nullptr);
    ctx->IASetPrimitiveTopology(D3D11_PRIMITIVE_TOPOLOGY_TRIANGLESTRIP);
    ctx->VSSetShader(vs, nullptr, 0);
    ctx->PSSetShader(ps, nullptr, 0);
    ctx->VSSetConstantBuffers(0, 1, &cb);
    ctx->PSSetConstantBuffers(0, 1, &cb);
    ctx->PSSetShaderResources(0, 1, &scene_srv);
    ctx->PSSetSamplers(0, 1, &sampler);
    for (const Lens &L : g.lenses) {
        if (L.hx < 1 || L.hy < 1) continue;
        LensCB c = {};
        float ex = L.hx * L.stretchX + L.shadowSoft + 4 * dp, ey = L.hy * L.stretchY + L.shadowSoft + L.shadowOff + 4 * dp;
        c.bounds[0] = L.cx - ex; c.bounds[1] = L.cy - ey; c.bounds[2] = L.cx + ex; c.bounds[3] = L.cy + ey;
        c.view[0] = (float)W; c.view[1] = (float)H;
        c.center[0] = L.cx; c.center[1] = L.cy;
        c.hs[0] = L.hx; c.hs[1] = L.hy;
        c.stretch[0] = L.stretchX; c.stretch[1] = L.stretchY;
        c.radius = L.radius; c.bevel = L.bevel; c.bendPx = L.refract; c.disp = L.disp; c.mag = L.mag; c.frost = sat(L.frost);
        c.rim = L.rim; c.inner = L.inner; c.topRefl = L.topRefl; c.caustic = L.caustic; c.px = dp;
        c.shadow = L.shadow > .003f ? fminf(1, L.shadow) : 0; c.shadowSoft = L.shadowSoft; c.shadowOff = L.shadowOff;
        for (int i = 0; i < 3; i++) {
            c.fc[i] = ((L.frostCenter >> (16 - 8 * i)) & 255) / 255.f;
            c.fe[i] = ((L.frostEdge >> (16 - 8 * i)) & 255) / 255.f;
        }
        D3D11_RECT clip = {0, (LONG)L.clipTop, W, H};
        ctx->RSSetScissorRects(1, &clip);
        ctx->UpdateSubresource(cb, 0, nullptr, &c, 0, 0);
        ctx->Draw(4, 0);
    }
    ID3D11ShaderResourceView *none = nullptr;
    ctx->PSSetShaderResources(0, 1, &none);
}

// 没有著色器时的简化玻璃：雾面加亮边
static void fallback_lenses()
{
    if (vs && ps) return;
    for (const Lens &L : g.lenses) {
        float hx = L.hx * L.stretchX, hy = L.hy * L.stretchY;
        D2D1_ROUNDED_RECT rr = D2D1::RoundedRect(D2D1::RectF(L.cx - hx, L.cy - hy, L.cx + hx, L.cy + hy), L.radius, L.radius);
        uint32_t c = L.frostCenter;
        dc->PushAxisAlignedClip(D2D1::RectF(0, L.clipTop, (float)W, (float)H), D2D1_ANTIALIAS_MODE_ALIASED);
        dc->FillRoundedRectangle(rr, g.brush((c & 0xFFFFFF) | (uint32_t)(255 * fmaxf(.25f, sat(L.frost))) << 24));
        dc->DrawRoundedRectangle(rr, g.brush(0x99FFFFFF), dp);
        dc->PopAxisAlignedClip();
    }
}

// ================================================================ 设定（登录档）

static const wchar_t *REG_KEY = L"Software\\CHY\\KeymapperPC";
static std::wstring cfg_port;
static float cfg_scale = 1;
static bool cfg_block = true;
static unsigned cfg_stop_mods = MOD_CONTROL | MOD_ALT, cfg_stop_vk = VK_F12;   // 结束（和开始）接管的组合键

static void load_settings()
{
    HKEY k;
    if (RegOpenKeyExW(HKEY_CURRENT_USER, REG_KEY, 0, KEY_READ, &k)) return;
    wchar_t buf[64] = {};
    DWORD size = sizeof buf - 2, v = 0, vs_ = sizeof v;
    if (!RegQueryValueExW(k, L"Port", nullptr, nullptr, (BYTE *)buf, &size)) cfg_port = buf;
    if (!RegQueryValueExW(k, L"Scale", nullptr, nullptr, (BYTE *)&v, &vs_)) cfg_scale = clampf(v / 1000.f, .25f, 4);
    vs_ = sizeof v;
    if (!RegQueryValueExW(k, L"BlockSystem", nullptr, nullptr, (BYTE *)&v, &vs_)) cfg_block = v != 0;
    vs_ = sizeof v;
    if (!RegQueryValueExW(k, L"StopKey", nullptr, nullptr, (BYTE *)&v, &vs_) && (v & 0xFF)) {   // 高 16 位 MOD_*，低 8 位 VK
        cfg_stop_mods = (v >> 16) & (MOD_CONTROL | MOD_ALT | MOD_SHIFT | MOD_WIN);
        cfg_stop_vk = v & 0xFF;
    }
    RegCloseKey(k);
}

static void save_settings()
{
    HKEY k;
    if (RegCreateKeyExW(HKEY_CURRENT_USER, REG_KEY, 0, nullptr, 0, KEY_WRITE, nullptr, &k, nullptr)) return;
    RegSetValueExW(k, L"Port", 0, REG_SZ, (const BYTE *)cfg_port.c_str(), (DWORD)(cfg_port.size() + 1) * 2);
    DWORD v = (DWORD)lroundf(cfg_scale * 1000);
    RegSetValueExW(k, L"Scale", 0, REG_DWORD, (const BYTE *)&v, sizeof v);
    v = cfg_block;
    RegSetValueExW(k, L"BlockSystem", 0, REG_DWORD, (const BYTE *)&v, sizeof v);
    v = cfg_stop_mods << 16 | cfg_stop_vk;
    RegSetValueExW(k, L"StopKey", 0, REG_DWORD, (const BYTE *)&v, sizeof v);
    RegCloseKey(k);
}

// ================================================================ 画面内容

static const uint32_t BLUE = 0xFF0A84FF, ORANGE = 0xFFFF9F0A, GREEN = 0xFF30D158, INDIGO = 0xFF5E5CE6, GRAY = 0xFF8E8E93;

static Slide *slide;
static Widget *port_tabs, *scale_slider, *block_switch, *mode_tabs;
// 手机系统：按下后到板子回报新模式前显示「切换中」；10 秒还没变就放弃（板子没收到或存档失败）
static const std::vector<std::wstring> MODE_NAMES = {L"Android", L"iPhone"};
static int mode_pending = -1;
static DWORD mode_pending_at;
static bool mode_failed;
static std::vector<Widget *> pages[3], bar_widgets;   // 每一页的控件（内容座标）；标题列上的（视窗座标）
static int page;                                        // 0 控制、1 烧录、2 更新
static Spring page_pos;                                 // 换页动画，跟著 page 走
static Widget *page_tabs;
static bool active_bar;                                 // 按住的控件在标题列上
static bool win_active = true, mouse_tracking;
struct CapButton { D2D1_RECT_F r{}; Spring hover, press; bool hot = false, down = false; };
static CapButton caps[2];                               // 标题列右边：0 缩小、1 关闭
// 烧录页
static bool fboard_b = true;
static int fmode = flash::AUTO;
static Widget *fboard_tabs, *fport_tabs, *fmode_tabs, *fprogress, *fhelp;
static Slide *fslide;
static std::vector<PortInfo> fports;
static std::vector<std::wstring> fport_names;
static std::wstring fport_choice;                       // 空 = 自动
static flash::State fs;
static int fs_last = flash::IDLE;
static DWORD flist_tried;
static std::vector<std::wstring> port_names;    // 分段选择里的串口（第 0 个是「自动」）
static BoardStatus st;
static Spring scrolls[3];
static float scroll_targets[3], content_hs[3];
static Widget *active;
static bool dark;
static POINT saved_cursor;

static std::wstring fmt(const wchar_t *f, ...)
{
    wchar_t buf[256];
    va_list a;
    va_start(a, f);
    _vsnwprintf(buf, 255, f, a);
    va_end(a);
    buf[255] = 0;
    return buf;
}

static int scale_step(float s) { return (int)lroundf(logf(s / .25f) / logf(16) * 100); }
static float step_scale(int k) { return .25f * powf(16, k / 100.f); }

static void refresh_ports()
{
    std::vector<PortInfo> all = list_ports();
    port_names = {L"自动"};
    for (auto &p : all) if (p.likely && port_names.size() < 4) port_names.push_back(p.name);
    for (auto &p : all) if (!p.likely && port_names.size() < 4) port_names.push_back(p.name);
    int sel = 0;
    if (!cfg_port.empty()) {
        auto it = std::find(port_names.begin(), port_names.end(), cfg_port);
        if (it == port_names.end()) { if (port_names.size() >= 4) port_names.pop_back(); port_names.push_back(cfg_port); sel = (int)port_names.size() - 1; }
        else sel = (int)(it - port_names.begin());
    }
    fports = all;
    fport_names = {L"自动"};
    for (auto &p : all) if (p.rom && fport_names.size() < 4) fport_names.push_back(p.name);
    for (auto &p : all) if (p.likely && !p.rom && fport_names.size() < 4) fport_names.push_back(p.name);
    for (auto &p : all) if (!p.likely && fport_names.size() < 4) fport_names.push_back(p.name);
    auto fit = std::find(fport_names.begin(), fport_names.end(), fport_choice);
    if (fit == fport_names.end()) fport_choice.clear();
    int fsel = fport_choice.empty() ? 0 : (int)(fit - fport_names.begin());
    if (fport_tabs) tabs_set(fport_tabs, fport_names, fsel);
    else fport_tabs = make_tabs(fport_names, fsel, [](int k) { fport_choice = k ? fport_names[k] : L""; flash::reset(); });
    if (port_tabs) tabs_set(port_tabs, port_names, sel);
    else port_tabs = make_tabs(port_names, sel, [](int k) {
        cfg_port = k == 0 ? L"" : port_names[k];
        io::set_port(cfg_port);
        save_settings();
    });
}

// 组合键的每一颗键（画键帽用）和整串文字（提示用）
static std::wstring vk_name(unsigned vk)
{
    if (vk >= VK_F1 && vk <= VK_F24) return fmt(L"F%u", vk - VK_F1 + 1);
    if ((vk >= '0' && vk <= '9') || (vk >= 'A' && vk <= 'Z')) return std::wstring(1, (wchar_t)vk);
    UINT sc = MapVirtualKeyW(vk, MAPVK_VK_TO_VSC_EX);
    LONG lp = (LONG)((sc & 0xFF) << 16);
    if ((sc & 0xFF00) == 0xE000) lp |= 1 << 24;          // 方向键、Insert、Delete 等扩充键
    wchar_t buf[64] = {};
    if (sc && GetKeyNameTextW(lp, buf, 63) > 0) return buf;
    return fmt(L"键 %u", vk);
}

static std::vector<std::wstring> stop_key_caps()
{
    std::vector<std::wstring> v;
    if (cfg_stop_mods & MOD_CONTROL) v.push_back(L"Ctrl");
    if (cfg_stop_mods & MOD_ALT) v.push_back(L"Alt");
    if (cfg_stop_mods & MOD_SHIFT) v.push_back(L"Shift");
    if (cfg_stop_mods & MOD_WIN) v.push_back(L"Win");
    v.push_back(vk_name(cfg_stop_vk));
    return v;
}

static std::wstring stop_key_text()
{
    std::wstring t;
    for (auto &c : stop_key_caps()) t += (t.empty() ? L"" : L"+") + c;
    return t;
}

static bool hotkey_ok = true;                   // 全域热键注册成功（失败 = 被别的程式占用）
static bool key_recording;                      // 正在等使用者按新的组合键
static DWORD key_recorded_at;                   // 刚录完：接下来放开 Alt 时别让 Windows 打开系统选单

static void register_hotkey()
{
    UnregisterHotKey(hwnd, 1);
    hotkey_ok = RegisterHotKey(hwnd, 1, cfg_stop_mods | MOD_NOREPEAT, cfg_stop_vk);
    io::set_stop_key(cfg_stop_mods, cfg_stop_vk);
    if (!hotkey_ok) trace("注册热键失败（mods=%u vk=%u），可能被别的程式占用", cfg_stop_mods, cfg_stop_vk);
}

static void record_key(bool on)
{
    key_recording = on;
    if (on) UnregisterHotKey(hwnd, 1);           // 录制时现在的组合键也要能按得到
    else register_hotkey();
}

// 「结束接管」那一列：点一下开始录新的组合键
struct KeyRow : Widget {
    bool pressed = false;
    float height(Gfx &, float) override { return 0; }
    void paint(Gfx &) override {}
    bool down(float, float, long) override { pressed = true; return true; }
    void up(float x, float y, long) override {
        if (pressed && x >= r.left && x <= r.right && y >= r.top && y <= r.bottom) record_key(!key_recording);
        pressed = false;
    }
    void cancel() override { pressed = false; }
};
static KeyRow *key_row;

// 能点的一块：有字就是胶囊按钮（filled = 主色底），没有字就是清单里的一列（按下时变色）
struct Tap : Widget {
    std::wstring label;
    bool filled = false, held = false;
    Spring press;
    std::function<void()> click;
    float height(Gfx &, float) override { return 0; }
    bool advance(float dt) override { return spring_step(press, held ? 1 : 0, 30, 1, dt); }
    bool inside(float x, float y) { return x >= r.left && x <= r.right && y >= r.top && y <= r.bottom; }
    bool down(float, float, long) override { held = true; return true; }
    void move(float x, float y, long) override { held = inside(x, y); }
    void up(float x, float y, long) override { if (held && inside(x, y) && click) click(); held = false; }
    void cancel() override { held = false; }
    void paint(Gfx &g) override {
        float p = sat(press.x), rad = (r.bottom - r.top) / 2;
        if (filled) g.fill_round(r.left, r.top, r.right, r.bottom, rad, mix_argb(enabled ? g.pal.fill : g.pal.track, 0xFF000000, .15f * p));
        else if (p > .01f) g.fill_round(r.left, r.top, r.right, r.bottom, label.empty() ? 26 * g.dp : rad, mix_argb(label.empty() ? g.pal.card : g.pal.bg, g.pal.rowPress, p));
        if (!label.empty()) g.text(label, (r.left + r.right) / 2, (r.top + r.bottom) / 2, filled ? 16 : 14,
                                   !filled ? g.pal.accent : enabled ? 0xFFFFFFFF : g.pal.sub, filled ? 600 : 400, CENTER);
    }
};

// ================================================================ 手机键位编辑（截图 + 局域网同步）

static bool keys_open;
static RECT keys_prev_rect;
static keyedit::State k_state;
static keyedit::Profile k_edit;
static int k_sel = -1, k_prof_rev = -1, k_shot_rev = -1, k_menu_sel = -1;
enum { KS_NONE = 0, KS_NODE, KS_JOY, KS_LOOK, KS_CURSOR };
static int k_sel_kind = KS_NONE;
static int k_bind_node = -1, k_bind_joy = -1, k_bind_toggle = 0;
static std::vector<keyedit::Profile> k_undo;
static std::wstring k_note;
static const int TOUCH_MS[4] = {0, 2, 4, 8};
static ID2D1Bitmap *k_bmp;
static bool k_decode_failed;
static bool k_was_connected;
static int k_drag_node = -1;
static bool k_drag_second;
enum { KD_NONE, KD_NODE, KD_NODE2, KD_CURSOR, KD_JOY, KD_JOY_SIZE, KD_SPRINT, KD_SPRINT_SIZE, KD_RANGE, KD_RANGE_SIZE, KD_LOOK, KD_LOOK_SIZE };
static int k_drag_kind = KD_NONE;
static float k_last_nx, k_last_ny;
static bool k_drag_undo;
static float k_insp_scroll, k_insp_max;
static D2D1_RECT_F k_insp_view = D2D1::RectF(0, 0, 0, 0);
static int k_insp_sel_kind = -1, k_insp_sel_index = -1;
struct KeySlider;
struct KeyCanvas;
struct KeySegment;
struct KeySwitch;
struct KeyField;
static Tap *keys_row;
static KeySlider *k_sx, *k_sy, *k_sc, *k_menu;
static KeyCanvas *k_canvas;
static Tap *k_allow, *k_deny, *k_save, *k_back;
static Tap *k_tb[9];
static KeyField *k_keyfield[5];
static KeySegment *k_seg[3];
static KeySwitch *k_sw[3];
static Tap *k_delete;
static std::vector<Widget *> k_widgets;
static float paint_keys(bool draw);
static void keys_refresh();
static void open_keys();
static void close_keys();
static void build_key_widgets();
static void kick();
static void push_undo();
static void set_joy_radius(float r);

static uint32_t ka(uint32_t c, float a) { return (c & 0xFFFFFF) | (uint32_t)lroundf(((c >> 24) & 255) * sat(a)) << 24; }

static uint32_t key_color(int type)
{
    switch (type) {
    case 2: return 0xFFFFA726;      // 切换
    case 3: return 0xFFAB47BC;      // 滑动
    case 4: return 0xFF26C6DA;      // 多功能
    case 5: return 0xFF8D6E63;      // 背包
    default: return 0xFFEF5350;     // 按住
    }
}

/** 紧凑的灵敏度滑条：自带名称和数值，值可以程序设置，供手机回传/重新打开时刷新。 */
struct KeySlider : Widget {
    std::wstring name;
    float lo = .05f, hi = 10, value = 1;
    int decimals = 2;
    std::wstring suffix;
    bool log = true, dragging = false;
    std::function<void(float)> set;
    std::function<void()> begin;

    float height(Gfx &gg, float) override { return 52 * gg.dp; }
    float at(float v) const
    {
        v = clampf(v, lo, hi);
        if (log) return logf(v / lo) / logf(hi / lo);
        return (v - lo) / (hi - lo);
    }
    float from(float t) const
    {
        t = clampf(t, 0, 1);
        return log ? lo * powf(hi / lo, t) : lo + (hi - lo) * t;
    }
    void setValue(float v) { value = clampf(v, lo, hi); }
    void apply(float x)
    {
        float x0 = r.left + 6 * g.dp, x1 = r.right - 6 * g.dp;
        value = from((x - x0) / fmaxf(1, x1 - x0));
        if (set) set(value);
    }
    bool down(float x, float, long) override { if (!enabled) return false; if (begin) begin(); dragging = true; apply(x); return true; }
    void move(float x, float, long) override { if (dragging) apply(x); }
    void up(float, float, long) override { dragging = false; }
    void cancel() override { dragging = false; }
    void paint(Gfx &gg) override
    {
        float dp = gg.dp, x0 = r.left + 6 * dp, x1 = r.right - 6 * dp;
        float y = r.bottom - 13 * dp, t = at(value);
        gg.text(name, r.left, r.top + 12 * dp, 13, enabled ? gg.pal.sub : gg.pal.ter);
        gg.text(fmt(L"%.*f", decimals, value) + suffix, r.right, r.top + 12 * dp, 13, enabled ? gg.pal.sub : gg.pal.ter, 400, RIGHT);
        gg.fill_round(x0, y - 2.5f * dp, x1, y + 2.5f * dp, 2.5f * dp, gg.pal.track);
        if (t > .002f) gg.fill_round(x0, y - 2.5f * dp, x0 + (x1 - x0) * t, y + 2.5f * dp, 2.5f * dp, enabled ? gg.pal.accent : gg.pal.ter);
        gg.fill_circle(x0 + (x1 - x0) * t, y, 7 * dp, enabled ? gg.pal.card : gg.pal.track);
        gg.dc->DrawEllipse(D2D1::Ellipse(D2D1::Point2F(x0 + (x1 - x0) * t, y), 7 * dp, 7 * dp), gg.brush(enabled ? gg.pal.accent : gg.pal.ter), 1.5f * dp);
    }
};

/** 分段选项：触发方式、按下后的行为、看的方式等。 */
struct KeySegment : Widget {
    std::wstring name;
    std::vector<std::wstring> options;
    int selected = 0;
    std::function<void(int)> pick;

    float height(Gfx &gg, float) override { return 64 * gg.dp; }

    bool down(float x, float, long) override
    {
        if (!enabled || options.empty()) return false;
        float w = (r.right - r.left) / (float)options.size();
        int k = (int)floorf((x - r.left) / fmaxf(1, w));
        k = k < 0 ? 0 : k >= (int)options.size() ? (int)options.size() - 1 : k;
        selected = k;
        if (pick) pick(k);
        return true;
    }

    void paint(Gfx &gg) override
    {
        float dp = gg.dp, y = r.top + 22 * dp, h = 30 * dp, gap = 4 * dp;
        gg.text(name, r.left, r.top + 10 * dp, 12, enabled ? gg.pal.sub : gg.pal.ter);
        if (options.empty()) return;
        float w = (r.right - r.left - gap * (options.size() - 1)) / (float)options.size();
        for (int i = 0; i < (int)options.size(); i++) {
            float x = r.left + i * (w + gap);
            bool on = i == selected;
            gg.fill_round(x, y, x + w, y + h, 15 * dp, on ? ka(gg.pal.fill, .20f) : gg.pal.track);
            gg.text(options[i], x + w / 2, y + h / 2, 12, !enabled ? gg.pal.ter : on ? gg.pal.accent : gg.pal.sub, on ? 650 : 400, CENTER);
        }
    }
};

/** 开关行：标签在左，开关在右。 */
struct KeySwitch : Widget {
    std::wstring name;
    bool value = false;
    std::function<void(bool)> set;
    float height(Gfx &gg, float) override { return 42 * gg.dp; }
    bool down(float, float, long) override
    {
        if (!enabled) return false;
        value = !value;
        if (set) set(value);
        return true;
    }
    void paint(Gfx &gg) override
    {
        float dp = gg.dp, cy = (r.top + r.bottom) / 2;
        gg.text(name, r.left, cy, 13, enabled ? gg.pal.text : gg.pal.ter);
        float x1 = r.right, x0 = x1 - 40 * dp, y0 = cy - 11 * dp, y1 = cy + 11 * dp;
        gg.fill_round(x0, y0, x1, y1, 11 * dp, enabled && value ? gg.pal.fill : gg.pal.track);
        float kx = value ? x1 - 11 * dp : x0 + 11 * dp;
        gg.fill_circle(kx, cy, 8 * dp, enabled ? gg.pal.card : gg.pal.track);
    }
};

/** 键值栏：整行可点，点一下进入“按下一个键/鼠标键”的绑定模式。 */
struct KeyField : Widget {
    std::wstring label;
    std::function<void()> click;
    float height(Gfx &gg, float) override { return 36 * gg.dp; }
    bool down(float, float, long) override
    {
        if (!enabled) return false;
        if (click) click();
        return true;
    }
    void paint(Gfx &gg) override
    {
        float dp = gg.dp, cy = (r.top + r.bottom) / 2;
        gg.fill_round(r.left, r.top + 3 * dp, r.right, r.bottom - 3 * dp, 12 * dp, gg.pal.track);
        gg.text(label, r.left + 12 * dp, cy, 13, enabled ? gg.pal.text : gg.pal.ter);
        gg.text(L"改", r.right - 12 * dp, cy, 11, enabled ? gg.pal.accent : gg.pal.ter, 500, RIGHT);
    }
};

static float sprint_radius(const keyedit::Profile &p) { return p.sprintSize > 0 ? p.sprintSize : p.joyR * .49f; }
static float sprint_y_of(const keyedit::Profile &p) { return fmaxf(0, p.joyY - p.joyR * p.sprintReach); }

/** 截图画布：画截图、摇杆/视角/游标叠加和键位圆点，并处理拖动键位。 */
struct KeyCanvas : Widget {
    float height(Gfx &, float) override { return 0; }

    bool geom(float &ox, float &oy, float &dw, float &dh) const
    {
        if (!k_bmp || k_state.imageW <= 0 || k_state.imageH <= 0) return false;
        float cw = r.right - r.left, ch = r.bottom - r.top;
        float s = fminf(cw / k_state.imageW, ch / k_state.imageH);
        dw = k_state.imageW * s; dh = k_state.imageH * s;
        ox = r.left + (cw - dw) / 2; oy = r.top + (ch - dh) / 2;
        return true;
    }

    bool down(float x, float y, long) override
    {
        if (!enabled || !k_state.connected || k_state.syncBusy || !k_bmp) return false;
        float ox, oy, dw, dh;
        if (!geom(ox, oy, dw, dh)) return false;
        float nx = (x - ox) / dw, ny = (y - oy) / dh;
        k_drag_kind = KD_NONE; k_drag_node = -1; k_drag_second = false; k_drag_undo = false;
        auto pick = [&](int kind, int selKind, int idx) {
            k_drag_kind = kind;
            k_drag_node = (kind == KD_NODE || kind == KD_NODE2) ? idx : -1;
            k_drag_second = kind == KD_NODE2;
            k_sel_kind = selKind;
            k_sel = (selKind == KS_NODE) ? idx : -1;
            k_last_nx = nx; k_last_ny = ny;
            k_drag_undo = false;
            kick();
            return true;
        };
        auto dist = [&](float ax, float ay) { return hypotf(x - ax, y - ay); };
        // 与手机 EditorView 一样的命中顺序：后添加的按键在上、游标、轮盘（含奔跑钮/随机框）、视角。
        for (int i = (int)k_edit.nodes.size() - 1; i >= 0; i--) {
            const keyedit::Node &n = k_edit.nodes[i];
            float cx = ox + n.x * dw, cy = oy + n.y * dh;
            float rad = fmaxf(n.size * fminf(dw, dh), 12 * g.dp);
            if (dist(cx, cy) <= fmaxf(24 * g.dp, rad + 3 * g.dp)) return pick(KD_NODE, KS_NODE, i);
            if ((n.type == 3 || n.type == 5) && dist(ox + n.x2 * dw, oy + n.y2 * dh) <= 20 * g.dp)
                return pick(KD_NODE2, KS_NODE, i);
        }
        if (dist(ox + k_edit.cursorX * dw, oy + k_edit.cursorY * dh) <= 22 * g.dp) return pick(KD_CURSOR, KS_CURSOR, -1);
        if (k_edit.joyOn) {
            float r = k_edit.joyR * dh;
            float jx = ox + k_edit.joyX * dw, jy = oy + k_edit.joyY * dh;
            float sR = sprint_radius(k_edit) * dh, sy = oy + sprint_y_of(k_edit) * dh;
            if (k_edit.sprintOn && dist(jx + sR, sy) <= 20 * g.dp) return pick(KD_SPRINT_SIZE, KS_JOY, -1);
            if (k_edit.sprintOn && dist(jx, sy) <= fmaxf(24 * g.dp, sR)) return pick(KD_SPRINT, KS_JOY, -1);
            if (dist(jx + r, jy) <= 20 * g.dp) return pick(KD_JOY_SIZE, KS_JOY, -1);
            if (dist(jx, jy) <= r) return pick(KD_JOY, KS_JOY, -1);
            if (k_edit.joyRangeOn) {
                float rx = ox + k_edit.joyRangeX * dw, ry = oy + k_edit.joyRangeY * dh;
                float rw = k_edit.joyRangeW * dw, rh = k_edit.joyRangeH * dh;
                if (dist(rx + rw, ry + rh) <= 20 * g.dp) return pick(KD_RANGE_SIZE, KS_JOY, -1);
                if (x >= rx && x <= rx + rw && y >= ry && y <= ry + rh) return pick(KD_RANGE, KS_JOY, -1);
            }
        }
        if (k_edit.lookOn) {
            float lx = ox + k_edit.lookX * dw, ly = oy + k_edit.lookY * dh;
            float lw = k_edit.lookW * dw, lh = k_edit.lookH * dh;
            if (dist(lx + lw, ly + lh) <= 20 * g.dp) return pick(KD_LOOK_SIZE, KS_LOOK, -1);
            if (x >= lx && x <= lx + lw && y >= ly && y <= ly + lh) return pick(KD_LOOK, KS_LOOK, -1);
        }
        if (k_sel_kind != KS_NONE) { k_sel_kind = KS_NONE; k_sel = -1; kick(); }
        return false;
    }

    void move(float x, float y, long) override
    {
        if (k_drag_kind == KD_NONE) return;
        float ox, oy, dw, dh;
        if (!geom(ox, oy, dw, dh)) return;
        float nx = (x - ox) / dw, ny = (y - oy) / dh;
        float dx = nx - k_last_nx, dy = ny - k_last_ny;
        k_last_nx = nx; k_last_ny = ny;
        if (fabsf(dx) < 1e-7f && fabsf(dy) < 1e-7f) return;
        if (!k_drag_undo) { push_undo(); k_drag_undo = true; }
        float aspect = k_edit.profileW > 0 && k_edit.profileH > 0 ? (float)k_edit.profileW / k_edit.profileH : dw / dh;
        if (k_drag_kind == KD_NODE || k_drag_kind == KD_NODE2) {
            if (k_drag_node < 0 || k_drag_node >= (int)k_edit.nodes.size()) return;
            keyedit::Node &n = k_edit.nodes[k_drag_node];
            if (k_drag_second) { n.x2 = clampf(n.x2 + dx, 0, 1); n.y2 = clampf(n.y2 + dy, 0, 1); }
            else { n.x = clampf(n.x + dx, 0, 1); n.y = clampf(n.y + dy, 0, 1); }
        } else if (k_drag_kind == KD_CURSOR) {
            k_edit.cursorX = clampf(k_edit.cursorX + dx, 0, 1);
            k_edit.cursorY = clampf(k_edit.cursorY + dy, 0, 1);
        } else if (k_drag_kind == KD_JOY) {
            k_edit.joyX = clampf(k_edit.joyX + dx, 0, 1);
            k_edit.joyY = clampf(k_edit.joyY + dy, 0, 1);
        } else if (k_drag_kind == KD_JOY_SIZE) {
            set_joy_radius(clampf(k_edit.joyR + dx * aspect, .04f, .4f));
        } else if (k_drag_kind == KD_SPRINT) {
            k_edit.sprintReach = clampf((k_edit.joyY - (sprint_y_of(k_edit) + dy)) / fmaxf(.001f, k_edit.joyR), 1.1f, 8.f);
        } else if (k_drag_kind == KD_SPRINT_SIZE) {
            k_edit.sprintSize = clampf(sprint_radius(k_edit) + dx * aspect, .012f, .3f);
        } else if (k_drag_kind == KD_RANGE || k_drag_kind == KD_RANGE_SIZE) {
            if (k_drag_kind == KD_RANGE_SIZE) {
                k_edit.joyRangeW = clampf(k_edit.joyRangeW + dx, .03f, 1 - k_edit.joyRangeX);
                k_edit.joyRangeH = clampf(k_edit.joyRangeH + dy, .03f, 1 - k_edit.joyRangeY);
            } else {
                k_edit.joyRangeX = clampf(k_edit.joyRangeX + dx, 0, 1 - k_edit.joyRangeW);
                k_edit.joyRangeY = clampf(k_edit.joyRangeY + dy, 0, 1 - k_edit.joyRangeH);
            }
        } else if (k_drag_kind == KD_LOOK || k_drag_kind == KD_LOOK_SIZE) {
            if (k_drag_kind == KD_LOOK_SIZE) {
                k_edit.lookW = clampf(k_edit.lookW + dx, .08f, 1 - k_edit.lookX);
                k_edit.lookH = clampf(k_edit.lookH + dy, .12f, 1 - k_edit.lookY);
            } else {
                k_edit.lookX = clampf(k_edit.lookX + dx, 0, 1 - k_edit.lookW);
                k_edit.lookY = clampf(k_edit.lookY + dy, 0, 1 - k_edit.lookH);
            }
        }
    }

    void up(float, float, long) override { k_drag_kind = KD_NONE; k_drag_node = -1; k_drag_second = false; k_drag_undo = false; }
    void cancel() override { k_drag_kind = KD_NONE; k_drag_node = -1; k_drag_second = false; k_drag_undo = false; }

    void paint(Gfx &gg) override
    {
        float dp = gg.dp;
        gg.fill_round(r.left, r.top, r.right, r.bottom, 16 * dp, gg.pal.card);
        float ox, oy, dw, dh;
        if (!geom(ox, oy, dw, dh)) {
            std::wstring s = k_state.waiting ? L"手机正在请求连接，请先在右侧允许"
                             : k_state.connected ? L"已连接手机，等待手机发送截图…"
                             : L"在手机 APP 或悬浮球里点「截图」发送截图，或从相册选图";
            gg.text(s, (r.left + r.right) / 2, (r.top + r.bottom) / 2, 15, gg.pal.sub, 400, CENTER);
            return;
        }
        D2D1_RECT_F dest = D2D1::RectF(ox, oy, ox + dw, oy + dh);
        gg.dc->DrawBitmap(k_bmp, &dest, 1.f, D2D1_BITMAP_INTERPOLATION_MODE_LINEAR);
        auto grip = [&](float gx, float gy) {
            gg.fill_circle(gx, gy, 9 * dp, 0xFFFFFFFF);
            gg.fill_circle(gx, gy, 6 * dp, 0xFF0071E3);
        };
        if (k_edit.lookOn) {
            D2D1_RECT_F lr = D2D1::RectF(ox + k_edit.lookX * dw, oy + k_edit.lookY * dh,
                                         ox + (k_edit.lookX + k_edit.lookW) * dw, oy + (k_edit.lookY + k_edit.lookH) * dh);
            gg.dc->FillRoundedRectangle(D2D1::RoundedRect(lr, 10 * dp, 10 * dp),
                                        gg.brush(ka(0xFF3F7FEA, k_sel_kind == KS_LOOK ? .22f : .10f)));
            gg.dc->DrawRoundedRectangle(D2D1::RoundedRect(lr, 10 * dp, 10 * dp), gg.brush(ka(0xFF3F7FEA, .8f)), 1.5f * dp);
            gg.text(L"视角", lr.left + 8 * dp, lr.top + 14 * dp, 11, ka(0xFFFFFFFF, .8f));
            grip(lr.right, lr.bottom);
        }
        if (k_edit.joyOn && k_edit.joyRangeOn) {
            float rx = ox + k_edit.joyRangeX * dw, ry = oy + k_edit.joyRangeY * dh;
            float rw = k_edit.joyRangeW * dw, rh = k_edit.joyRangeH * dh;
            D2D1_RECT_F rr = D2D1::RectF(rx, ry, rx + rw, ry + rh);
            gg.dc->FillRectangle(rr, gg.brush(ka(0xFF66BB6A, .07f)));
            uint32_t rc = ka(0xFF66BB6A, .8f);
            gg.line(rx, ry, rx + rw, ry, 1.3f * dp, rc, true);
            gg.line(rx + rw, ry, rx + rw, ry + rh, 1.3f * dp, rc, true);
            gg.line(rx + rw, ry + rh, rx, ry + rh, 1.3f * dp, rc, true);
            gg.line(rx, ry + rh, rx, ry, 1.3f * dp, rc, true);
            grip(rx + rw, ry + rh);
        }
        if (k_edit.joyOn) {
            D2D1_ELLIPSE e = D2D1::Ellipse(D2D1::Point2F(ox + k_edit.joyX * dw, oy + k_edit.joyY * dh),
                                           k_edit.joyR * dh, k_edit.joyR * dh);
            gg.dc->FillEllipse(e, gg.brush(ka(0xFF2FBE70, k_sel_kind == KS_JOY ? .20f : .10f)));
            gg.dc->DrawEllipse(e, gg.brush(ka(0xFF2FBE70, .8f)), 1.5f * dp);
            gg.dc->DrawEllipse(D2D1::Ellipse(e.point, e.radiusX * .35f, e.radiusY * .35f), gg.brush(ka(0xFFFFFFFF, .35f)), 1.2f * dp);
            gg.text(L"轮盘", e.point.x - e.radiusX + 8 * dp, e.point.y - e.radiusY - 8 * dp, 11, ka(0xFFFFFFFF, .8f));
            if (k_edit.sprintOn) {
                float sR = sprint_radius(k_edit) * dh, sy = oy + sprint_y_of(k_edit) * dh;
                D2D1_ELLIPSE se = D2D1::Ellipse(D2D1::Point2F(e.point.x, sy), sR, sR);
                gg.dc->FillEllipse(se, gg.brush(ka(0xFFFFB74D, .10f)));
                gg.dc->DrawEllipse(se, gg.brush(ka(0xFFFFB74D, .85f)), 1.4f * dp);
                if (sR >= 12 * dp) gg.text(L"Shift", e.point.x, sy, 10, ka(0xFFFFFFFF, .85f), 500, CENTER);
                grip(e.point.x + sR, sy);
            }
            grip(e.point.x + e.radiusX, e.point.y);
        }

        for (int i = 0; i < (int)k_edit.nodes.size(); i++) {
            const keyedit::Node &n = k_edit.nodes[i];
            float cx = ox + n.x * dw, cy = oy + n.y * dh;
            float rad = fmaxf(n.size * fminf(dw, dh), 12 * dp);
            uint32_t col = key_color(n.type);
            if (n.type == 3 || n.type == 5) {
                float sx = ox + n.x2 * dw, sy = oy + n.y2 * dh;
                gg.line(cx, cy, sx, sy, 1.5f * dp, ka(0xFFFFFFFF, .7f), n.type == 5);
                if (n.type == 3) grip(sx, sy);
                else {
                    gg.fill_circle(sx, sy, 10 * dp, 0xFF8D6E63);
                    gg.dc->DrawEllipse(D2D1::Ellipse(D2D1::Point2F(sx, sy), 10 * dp, 10 * dp), gg.brush(0xFFFFFFFF), 1.4f * dp);
                    gg.text(L"关", sx, sy, 10, 0xFFFFFFFF, 600, CENTER);
                }
            }
            if (n.type == keyedit::MENU && ((k_sel_kind == KS_NODE && i == k_sel) || k_edit.nodes.size() < 12)) {
                float mr = n.menuR * dh;
                gg.dc->DrawEllipse(D2D1::Ellipse(D2D1::Point2F(cx, cy), mr, mr), gg.brush(ka(col, .55f)), 1.3f * dp);
            }
            gg.fill_circle(cx, cy, rad, col);
            gg.dc->DrawEllipse(D2D1::Ellipse(D2D1::Point2F(cx, cy), rad, rad), gg.brush(0xD0101820), 1.2f * dp);
            if (k_sel_kind == KS_NODE && i == k_sel) {
                gg.dc->DrawEllipse(D2D1::Ellipse(D2D1::Point2F(cx, cy), rad + 4 * dp, rad + 4 * dp), gg.brush(0xFFFFFFFF), 2 * dp);
            }
            std::wstring label = n.label.empty() ? fmt(L"0x%02X", n.code) : n.label;
            gg.text(label, cx + 1 * dp, cy + rad + 11 * dp, 11, ka(0xFF000000, .65f), 600, CENTER);
            gg.text(label, cx, cy + rad + 10 * dp, 11, 0xFFFFFFFF, 600, CENTER);
        }
        float cux = ox + k_edit.cursorX * dw, cuy = oy + k_edit.cursorY * dh;
        uint32_t cc = k_sel_kind == KS_CURSOR ? 0xFFFFFFFF : ka(0xFFFFFFFF, .85f);
        gg.line(cux - 14 * dp, cuy, cux - 4 * dp, cuy, 1.4f * dp, cc);
        gg.line(cux + 4 * dp, cuy, cux + 14 * dp, cuy, 1.4f * dp, cc);
        gg.line(cux, cuy - 14 * dp, cux, cuy - 4 * dp, 1.4f * dp, cc);
        gg.line(cux, cuy + 4 * dp, cux, cuy + 14 * dp, 1.4f * dp, cc);
        gg.fill_circle(cux, cuy, 2 * dp, cc);
    }
};

static Tap *fw_row, *about_row, *update_go, *update_web, *update_later;
static bool adv_open;
static Tap *adv_row, *help_row;
static update::State us;
static bool updateAutoPending = true;      // 每次启动自动提示一次新版，可按「稍后」关掉
static void update_sync();
static void go_page(int k);

static void begin_capture()
{
    if (io::capturing() || us.forced) return;
    if (key_recording) record_key(false);
    SetForegroundWindow(hwnd);
    GetCursorPos(&saved_cursor);
    RECT rc;
    GetClientRect(hwnd, &rc);
    POINT c = {rc.right / 2, rc.bottom / 2};
    ClientToScreen(hwnd, &c);
    RECT clip = {c.x, c.y, c.x + 1, c.y + 1};
    ClipCursor(&clip);
    SetCursor(nullptr);
    io::begin_capture();
    SetTimer(hwnd, 2, 200, nullptr);
}

static void end_capture()
{
    if (!io::capturing()) return;
    io::end_capture();
    KillTimer(hwnd, 2);
    ClipCursor(nullptr);
    SetCursorPos(saved_cursor.x, saved_cursor.y);
    if (slide->done()) slide->unlock();
    update_sync();
}

static void build_widgets()
{
    slide = make_slide(L"滑动开始接管", L"正在接管", L"接管中", false);
    slide->confirm = [](Slide *s) {
        begin_capture();
        if (io::capturing()) s->success(); else s->unlock();
    };
    slide->stop = [] { end_capture(); };
    refresh_ports();
    scale_slider = make_slider(100, scale_step(cfg_scale), [](int k) { cfg_scale = step_scale(k); io::set_scale(cfg_scale); }, [] { save_settings(); });
    block_switch = make_switch(cfg_block, [](bool v) { cfg_block = v; io::set_block_system(v); save_settings(); });
    key_row = new KeyRow;
    mode_tabs = make_tabs(MODE_NAMES, 0, [](int k) {
        if (!st.board || st.ios < 0) return;
        if (k == (mode_pending >= 0 ? mode_pending : st.ios)) return;
        mode_pending = k;
        mode_pending_at = GetTickCount();
        mode_failed = false;
        io::request_mode(k == 1);               // 计时器 1 每 0.5 秒重画，逾时会在画面上恢复
    });
    fw_row = new Tap;
    fw_row->click = [] { if (fs.state != flash::RUNNING) { fboard_b = true; tabs_set(fboard_tabs, {L"S3-B", L"S3-A"}, 0); } go_page(1); };
    about_row = new Tap;
    about_row->click = [] { if (us.available && fs.state != flash::RUNNING) go_page(2); else update::check(true); };
    keys_row = new Tap;
    keys_row->click = [] { open_keys(); };
    adv_row = new Tap;
    adv_row->click = [] { if (!key_recording && !us.forced) adv_open = !adv_open; };
    help_row = new Tap;
    help_row->click = [] {
        std::wstring s = L"操作说明\n\n"
            L"接管：把滑块拖到最右边，或按 Ctrl+Alt+F12。接管时鼠标光标会隐藏，键鼠只送到手机。\n\n"
            L"连线：程序会自动寻找有回应的板子串口，也可以点「板子」右边的选项手动选择。手机系统要和手机一致，切换后板子会重启约 2 秒，键位保留。\n\n"
            L"高级设置：鼠标倍率会乘在电脑送出的鼠标位移上；「挡住系统按键」可避免 Win 键和 Alt+Tab 切走游戏。\n\n"
            L"手机键位：手机先系统截图，再在 APP 或悬浮球里点「发送截图到电脑」；电脑点「手机键位编辑」查看截图、拖动键位、调灵敏度，保存后会经手机写回板子。\n\n";
        s += APP_NOTICE;
        MessageBoxW(hwnd, s.c_str(), APP_NAME, MB_ICONINFORMATION);
    };
    pages[0] = {slide, port_tabs, mode_tabs, scale_slider, block_switch, key_row, keys_row, about_row, fw_row, adv_row, help_row};
    update_go = new Tap;
    update_go->filled = true;
    update_go->click = [] { update::download(); };
    update_web = new Tap;
    update_web->click = [] { ShellExecuteW(hwnd, L"open", update::url().c_str(), nullptr, nullptr, SW_SHOWNORMAL); };
    update_later = new Tap;
    update_later->label = L"稍后";
    update_later->click = [] { go_page(0); };
    pages[2] = {update_go, update_web, update_later};
    build_key_widgets();
}

// 2026121402 → 「2026-12-14 第 2 版」
static std::wstring fw_name(int v)
{
    return v <= 0 ? std::wstring(L"没有版本号的旧版") : fmt(L"%d-%02d-%02d 第 %d 版", v / 1000000, v / 10000 % 100, v / 100 % 100, v % 100);
}
static bool fw_old() { return st.board && st.fw < update::want_fw(); }

// 卡片：圆角 26，里面的列之间画分隔线（从文字开始）
struct Card { float l, t, r, b; };

static void row_icon(float l, float cy, Icon ic, uint32_t color)
{
    g.fill_round(l + 16 * dp, cy - 15 * dp, l + 46 * dp, cy + 15 * dp, 8 * dp, color);
    g.icon(ic, l + 31 * dp, cy, 19 * dp, 0xFFFFFFFF);
}

static void separator(float l, float r, float y) { g.line(l + 58 * dp, y, r, y, fmaxf(1, dp / 3), g.pal.line); }

static float keycap(const std::wstring &s, float right, float cy)
{
    float w = fmaxf(30 * dp, g.text_width(s, 14, 700) + 16 * dp), h = 28 * dp, l = right - w;
    g.fill_round(l, cy - h / 2, right, cy + h / 2, 7 * dp, dark ? 0xFF141416 : 0xFFC7C7CC);
    g.fill_round(l, cy - h / 2, right, cy + h / 2 - 1.5f * dp, 7 * dp, dark ? 0xFF3A3A3C : 0xFFF2F2F5);
    g.text(s, l + w / 2, cy - .75f * dp, 14, g.pal.text, 700, CENTER);
    return l;
}

// 讯号链：键鼠 → 电脑 → 板子 → 手机。每一段 0 = 不知道（虚线）、1 = 通（绿）、2 = 断（橘色叉）
static void chain(float l, float r, float top, const int seg[3])
{
    static const wchar_t *NAMES[4] = {L"键鼠", L"电脑", L"板子", L"手机"};
    static const Icon ICS[4] = {IC_KEYBOARD, IC_PC, IC_CHIP, IC_PHONE};
    float b = 46 * dp, step = (r - l - b) / 3, mid = top + b / 2;
    for (int i = 0; i < 4; i++) {
        float x = l + i * step, cx = x + b / 2;
        bool on = (i == 0 && seg[0] == 1) || (i > 0 && seg[i - 1] == 1) || (i < 3 && seg[i] == 1);
        g.fill_round(x, top, x + b, top + b, 14 * dp, g.pal.cell2);
        g.icon(ICS[i], cx, mid, 22 * dp, on ? g.pal.text : g.pal.sub);
        g.text(NAMES[i], cx, top + b + 16 * dp, 13, g.pal.sub, 400, CENTER);
        if (i == 3) break;
        float a = x + b + 7 * dp, e = x + step - 7 * dp, m = (a + e) / 2, k = 4.5f * dp;
        if (seg[i] == 2) {
            g.line(m - k, mid - k, m + k, mid + k, 2 * dp, g.pal.warn);
            g.line(m - k, mid + k, m + k, mid - k, 2 * dp, g.pal.warn);
        } else {
            g.line(a, mid, e, mid, 2 * dp, seg[i] == 1 ? g.pal.good : g.pal.ter, seg[i] != 1);
        }
    }
}

static float place(Widget *w, float l, float t, float width)
{
    float h = w->height(g, width);
    w->r = D2D1::RectF(l, t, l + width, t + h);
    return h;
}

// 画整个画面（也算出每个控件的位置）。回传内容高度
static float paint_scene_legacy(bool draw)
{
    float pad = 16 * dp, l = pad, r = W - pad, y = 12 * dp;
    bool capturing = io::capturing();
    int mouse_hz, frames;
    io::rates(&mouse_hz, &frames);

    // ---------------- 状态卡片
    std::wstring title, detail;
    uint32_t dot;
    int seg[3] = {capturing ? 1 : 0, st.board || st.open ? 1 : 2, st.board ? (st.phone ? 1 : 2) : 0};
    if (fs.state == flash::RUNNING) { title = L"正在烧录"; detail = L"烧录页正在用串口，烧完会自动连回"; dot = BLUE; }
    else if (!st.open) { title = L"找不到板子"; detail = L"用 USB 线把板子的 COM 口接到电脑"; dot = g.pal.warn; }
    else if (!st.board) { title = L"板子没有回应"; detail = st.port + L" 开著，但没收到板子的状态。板子可能是旧版韧体"; dot = g.pal.warn; }
    else if (!st.phone) { title = L"手机没接上"; detail = L"板子已连线（" + st.port + L"），把板子的 USB 口接到手机"; dot = g.pal.warn; }
    else if (capturing) {
        title = L"接管中";
        detail = fmt(L"滑鼠 %d Hz · 每秒送出 %d 帧", mouse_hz, frames);
        if (st.src == 0) detail = L"板子正在用 S3-A 的键鼠，电脑送的会被忽略";
        dot = g.pal.good;
    } else {
        title = L"准备就绪";
        detail = st.port + (st.ios == 1 ? std::wstring(L" · iPhone 模式（游标用 AssistiveTouch 指标）")
                            : st.app ? L" · 手机上的悬浮球已开" : L" · 手机上的悬浮球没开，游戏游标不会显示");
        dot = g.pal.good;
    }
    float card_t = y, card_b = y + 158 * dp;
    if (draw) {
        g.fill_round(l, card_t, r, card_b, 26 * dp, g.pal.card);
        g.fill_circle(l + 24 * dp, card_t + 30 * dp, 5 * dp, dot);
        g.text(title, l + 38 * dp, card_t + 30 * dp, 20, g.pal.text, 700);
        g.text(detail, l + 20 * dp, card_t + 56 * dp, 13, g.pal.sub);
        chain(l + 20 * dp, r - 20 * dp, card_t + 78 * dp, seg);
    }
    y = card_b;

    // ---------------- 固件版本校验：板子的固件太旧才出现，点了到烧录页
    fw_row->r = D2D1::RectF(-100, -100, -100, -100);
    if (fw_old() && fs.state != flash::RUNNING) {
        std::wstring s = L"板子上是" + std::wstring(st.fw > 0 ? L" " : L"") + fw_name(st.fw) + L"，需要 " + fw_name(update::want_fw()) + L"。旧固件会让部分设定没有作用。点这里到「烧录」更新，键位会保留。";
        y += 12 * dp;
        float fh = g.para(s, l + 58 * dp, 0, r - l - 78 * dp, 13, 0, false), ft = y;
        y += 40 * dp + fh + 14 * dp;
        fw_row->r = D2D1::RectF(l, ft, r, y);
        if (draw) {
            g.fill_round(l, ft, r, y, 26 * dp, g.pal.card);
            fw_row->paint(g);
            row_icon(l, ft + 31 * dp, IC_CHIP, ORANGE);
            g.text(L"S3-B 固件要更新", l + 58 * dp, ft + 24 * dp, 16, g.pal.warn, 600);
            g.para(s, l + 58 * dp, ft + 38 * dp, r - l - 78 * dp, 13, g.pal.sub);
        }
    }

    // ---------------- 滑动确认
    slide->enabled = st.open && fs.state != flash::RUNNING;
    if (!st.open && !slide->done()) slide->set_labels(L"先接上板子", L"正在接管", L"接管中");
    else slide->set_labels(L"滑动开始接管", L"正在接管", L"接管中");
    y += 14 * dp;
    y += place(slide, l - 16 * dp, y - 14 * dp, r - l + 32 * dp) - 28 * dp;
    if (draw) slide->paint(g);
    std::wstring hint = capturing ? L"键盘滑鼠现在只送到手机。按 " + stop_key_text() + L" 结束接管，滑鼠游标就会回来。"
                                  : L"滑到最右边开始接管，也可以按 " + stop_key_text() + L"。接管时游标会藏起来，键盘滑鼠只送到手机。";
    y += 10 * dp;
    y += g.para(hint, l + 20 * dp, y, r - l - 40 * dp, 13, g.pal.sub, draw) + 4 * dp;

    // ---------------- 连线
    if (draw) g.text(L"连线", l + 20 * dp, y + 30 * dp, 13, g.pal.sub);
    y += 44 * dp;
    float t = y, rowh = 52 * dp;
    float tw = port_tabs->width(g), th = port_tabs->height(g, tw), m = 8 * dp;
    float row1 = t + rowh / 2, row2 = t + rowh * 1.5f, row3 = t + rowh * 2.5f;
    if (draw) g.fill_round(l, t, r, t + rowh * 3, 26 * dp, g.pal.card);
    port_tabs->r = D2D1::RectF(r - 16 * dp + m - tw, row1 - th / 2, r - 16 * dp + m, row1 + th / 2);
    // 手机系统：板子回报了模式才能切换
    if (mode_pending >= 0 && st.board && st.ios == mode_pending) mode_pending = -1;
    if (mode_pending >= 0 && GetTickCount() - mode_pending_at > 10000) { mode_pending = -1; mode_failed = true; }
    bool mode_known = st.board && st.ios >= 0;
    tabs_set(mode_tabs, MODE_NAMES, mode_pending >= 0 ? mode_pending : st.ios == 1);
    float mw = mode_tabs->width(g), mh = mode_tabs->height(g, mw);
    mode_tabs->r = mode_known || mode_pending >= 0 ? D2D1::RectF(r - 16 * dp + m - mw, row3 - mh / 2, r - 16 * dp + m, row3 + mh / 2)
                                                   : D2D1::RectF(-100, -100, -100, -100);
    std::wstring mode_sub = mode_pending >= 0 ? L"切换中，板子正在重新开机…"
                          : mode_failed ? L"板子没有切换，请再试一次"
                          : st.ios == 1 ? L"iPhone 要先打开「缩放」" : L"";
    if (draw) {
        row_icon(l, row1, IC_CHIP, BLUE);
        g.text(L"板子", l + 58 * dp, row1, 16, g.pal.text);
        port_tabs->paint(g);
        separator(l, r, t + rowh);
        row_icon(l, row2, IC_WAVE, GREEN);
        g.text(L"回报率", l + 58 * dp, row2, 16, g.pal.text);
        g.text(capturing ? fmt(L"滑鼠 %d Hz · %d 帧/秒", mouse_hz, frames) : std::wstring(L"接管时显示"), r - 16 * dp, row2, 15, g.pal.sub, 400, RIGHT);
        separator(l, r, t + rowh * 2);
        row_icon(l, row3, IC_PHONE, ORANGE);
        if (mode_sub.empty()) g.text(L"手机系统", l + 58 * dp, row3, 16, g.pal.text);
        else {
            g.text(L"手机系统", l + 58 * dp, row3 - 9 * dp, 16, g.pal.text);
            g.text(mode_sub, l + 58 * dp, row3 + 11 * dp, 13, mode_failed && mode_pending < 0 ? g.pal.warn : g.pal.sub);
        }
        if (mode_known || mode_pending >= 0) mode_tabs->paint(g);
        else g.text(st.board ? L"板子韧体太旧" : L"接上板子后可切换", r - 16 * dp, row3, 15, g.pal.sub, 400, RIGHT);
    }
    y = t + rowh * 3 + 8 * dp;
    std::wstring foot = st.open ? L"目前用 " + st.port + L"。自动会试每个 CH34x 和 ESP32 的串口，找到会回报状态的板子。"
                                : L"自动会试每个 CH34x 和 ESP32 的串口，找到会回报状态的板子。找不到时可以直接选串口。";
    foot += L"\n手机系统要和接的手机一致，换了之后板子会重新开机（约 2 秒），键位会保留。iPhone／iPad 要先在「设定 → 辅助使用 → 缩放」打开缩放，垫底位置在板子的网页上调。";
    y += g.para(foot, l + 20 * dp, y, r - l - 40 * dp, 13, g.pal.sub, draw);

    // ---------------- 接管
    if (draw) g.text(L"接管", l + 20 * dp, y + 30 * dp, 13, g.pal.sub);
    y += 44 * dp;
    t = y;
    float slider_h = scale_slider->height(g, r - l), r1 = t + 26 * dp;
    float slider_t = t + 34 * dp, row_a = slider_t + slider_h - 6 * dp, sw_c = row_a + rowh / 2, key_c = row_a + rowh * 1.5f;
    float bottom = row_a + rowh * 2;
    scale_slider->r = D2D1::RectF(l + 16 * dp - 20 * dp, slider_t, r - 16 * dp + 20 * dp, slider_t + slider_h);
    float sww = block_switch->width(g), swh = block_switch->height(g, sww);
    block_switch->r = D2D1::RectF(r - 16 * dp + 10 * dp - sww, sw_c - swh / 2, r - 16 * dp + 10 * dp, sw_c + swh / 2);
    if (draw) {
        g.fill_round(l, t, r, bottom, 26 * dp, g.pal.card);
        row_icon(l, r1, IC_CURSOR, ORANGE);
        g.text(L"滑鼠倍率", l + 58 * dp, r1, 16, g.pal.text);
        g.text(fmt(L"%.2f×", cfg_scale), r - 16 * dp, r1, 15, g.pal.sub, 400, RIGHT);
        scale_slider->paint(g);
        separator(l, r, row_a);
        row_icon(l, sw_c, IC_SHIELD, INDIGO);
        g.text(L"挡住系统按键", l + 58 * dp, sw_c - 9 * dp, 16, g.pal.text);
        g.text(L"Win 键、Alt+Tab 不会切走游戏", l + 58 * dp, sw_c + 11 * dp, 13, g.pal.sub);
        block_switch->paint(g);
        separator(l, r, row_a + rowh);
        row_icon(l, key_c, IC_KEYBOARD, key_recording ? BLUE : GRAY);
        std::wstring sub = key_recording ? L"按下新的组合键，Esc 取消"
                         : !hotkey_ok ? L"被别的程式占用，接管前要用滑动开始"
                         : L"点一下更改，也用来开始接管";
        g.text(L"结束接管", l + 58 * dp, key_c - 9 * dp, 16, g.pal.text);
        g.text(sub, l + 58 * dp, key_c + 11 * dp, 13, !key_recording && !hotkey_ok ? g.pal.warn : g.pal.sub);
        if (key_recording) g.text(L"等待按键…", r - 16 * dp, key_c, 15, BLUE, 600, RIGHT);
        else {
            auto caps_ = stop_key_caps();
            float x = r - 16 * dp + 6 * dp;
            for (int i = (int)caps_.size() - 1; i >= 0; i--) x = keycap(caps_[i], x - 6 * dp, key_c);
        }
    }
    key_row->r = D2D1::RectF(l, row_a + rowh, r, bottom);
    y = bottom + 8 * dp;
    std::wstring note = L"滑鼠倍率是电脑送出去的位移再乘上这个数。视角灵敏度建议在手机 APP 调，这里维持 1.00。键位一样在手机 APP 或板子的网页上设定。";
    if (!vs || !ps) note += L"\n\n这台电脑编译不了玻璃著色器，改用简化的画法。错误记录在 %TEMP%\\keymapper-pc.log。";
    y += g.para(note, l + 20 * dp, y, r - l - 40 * dp, 13, g.pal.sub, draw);

    // ---------------- 手机键位（截图 + 局域网）
    if (draw) g.text(L"手机键位", l + 20 * dp, y + 30 * dp, 13, g.pal.sub);
    y += 44 * dp;
    keys_row->r = D2D1::RectF(l, y, r, y + rowh);
    keys_row->enabled = !io::capturing() && fs.state != flash::RUNNING && !keys_open;
    if (draw) {
        g.fill_round(l, y, r, y + rowh, 26 * dp, g.pal.card);
        keys_row->paint(g);
        row_icon(l, y + rowh / 2, IC_PHONE, GREEN);
        g.text(L"手机键位编辑", l + 58 * dp, y + rowh / 2 - 9 * dp, 16, g.pal.text);
        g.text(L"用手机截图在电脑上调键位和灵敏度", l + 58 * dp, y + rowh / 2 + 11 * dp, 13, g.pal.sub);
        g.icon(IC_CHEVRON, r - 18 * dp, y + rowh / 2, 16 * dp, g.pal.sub);
    }
    y += rowh + 8 * dp;

    // ---------------- 关于
    if (draw) g.text(L"关于", l + 20 * dp, y + 30 * dp, 13, g.pal.sub);
    y += 44 * dp;
    about_row->r = D2D1::RectF(l, y, r, y + rowh);
    if (draw) {
        g.fill_round(l, y, r, y + rowh, 26 * dp, g.pal.card);
        about_row->paint(g);
        row_icon(l, y + rowh / 2, IC_CLOUD, BLUE);
        g.text(L"版本 " APP_VERSION, l + 58 * dp, y + rowh / 2, 16, g.pal.text);
        g.text(us.checking ? L"检查中…" : us.available ? L"有新版 " + us.version : us.check_failed ? L"读不到更新资料，点一下重试" : L"已是最新版",
               r - 16 * dp, y + rowh / 2, 15, us.available ? g.pal.accent : g.pal.sub, 400, RIGHT);
    }
    y += rowh + 8 * dp;
    y += g.para(APP_NOTICE, l + 20 * dp, y, r - l - 40 * dp, 13, g.pal.sub, draw);
    return y + 24 * dp;
}

static float bar_h();

// ================================================================ 控制页（方案 A：浅色、紧凑、单栏卡片）

static float paint_scene(bool draw)
{
    float pad = 16 * dp, l = pad, r = W - pad, y = 12 * dp;
    bool capturing = io::capturing();
    int mouse_hz, frames;
    io::rates(&mouse_hz, &frames);

    // ---------------- 状态条
    std::wstring title, detail;
    uint32_t dot;
    if (fs.state == flash::RUNNING) { title = L"正在烧录"; detail = L"串口暂时被烧录页占用"; dot = BLUE; }
    else if (!st.open) { title = L"找不到板子"; detail = L"用 USB 线连接板子"; dot = g.pal.warn; }
    else if (!st.board) { title = L"板子没有回应"; detail = st.port + L" 没有回应"; dot = g.pal.warn; }
    else if (!st.phone) { title = L"手机没接上"; detail = st.port + L" · 手机未连接"; dot = g.pal.warn; }
    else if (capturing) {
        title = L"接管中";
        detail = st.src == 0 ? L"正在使用 S3-A 键鼠" : fmt(L"鼠标 %d Hz · %d 帧/秒", mouse_hz, frames);
        dot = g.pal.good;
    } else {
        title = L"准备就绪";
        detail = st.port + L" · 手机已连接" + (st.ios == 1 ? L" · iPhone 模式" : st.app ? L" · 悬浮球已开启" : L" · 悬浮球未开启");
        dot = g.pal.good;
    }
    float stripH = 42 * dp;
    if (draw) {
        g.fill_round(l, y, r, y + stripH, stripH / 2, g.pal.card);
        g.fill_circle(l + 22 * dp, y + stripH / 2, 5 * dp, dot);
        g.text(title, l + 38 * dp, y + stripH / 2, 16, g.pal.text, 650);
        g.text(detail, r - 18 * dp, y + stripH / 2, 12, g.pal.sub, 400, RIGHT);
    }
    y += stripH + 10 * dp;

    // ---------------- 滑动开始接管
    slide->enabled = st.open && fs.state != flash::RUNNING;
    if (!st.open && !slide->done()) slide->set_labels(L"先接上板子", L"正在接管", L"接管中");
    else slide->set_labels(L"滑动开始接管", L"正在接管", L"接管中");
    float slideT = y, slideCardH = 112 * dp;
    if (draw) g.fill_round(l, slideT, r, slideT + slideCardH, 24 * dp, g.pal.card);
    y += 6 * dp;
    float slideH = place(slide, l - 16 * dp, y, r - l + 32 * dp);
    if (draw) slide->paint(g);
    std::wstring hint = capturing ? L"按 " + stop_key_text() + L" 结束接管，鼠标光标会回来"
                                  : L"滑到最右开始接管，或按 " + stop_key_text();
    if (draw) g.text(hint, (l + r) / 2, slideT + 98 * dp, 12, g.pal.sub, 400, CENTER);
    y = slideT + slideCardH + 10 * dp;

    // ---------------- 连接
    if (mode_pending >= 0 && st.board && st.ios == mode_pending) mode_pending = -1;
    if (mode_pending >= 0 && GetTickCount() - mode_pending_at > 10000) { mode_pending = -1; mode_failed = true; }
    bool mode_known = st.board && st.ios >= 0;
    tabs_set(mode_tabs, MODE_NAMES, mode_pending >= 0 ? mode_pending : st.ios == 1);
    std::wstring mode_sub = mode_pending >= 0 ? L"切换中，板子正在重新开机…"
                          : mode_failed ? L"板子没有切换，请再试一次"
                          : st.ios == 1 ? L"iPhone 要先打开「缩放」" : L"";
    std::wstring fwRight;
    uint32_t fwColor = g.pal.sub;
    if (st.board) {
        fwRight = fw_name(st.fw);
        if (fw_old()) { fwRight += L" · 要更新"; fwColor = g.pal.warn; }
        else fwRight += L" · 已是最新";
    } else fwRight = st.open ? L"等待板子回报" : L"接上板子后显示";

    float t = y, rh = 48 * dp;
    float row1 = t + rh * .5f, row2 = t + rh * 1.5f, row3 = t + rh * 2.5f, row4 = t + rh * 3.5f, row5 = t + rh * 4.5f;
    if (draw) g.fill_round(l, t, r, t + rh * 5, 24 * dp, g.pal.card);
    float tw = port_tabs->width(g), th = port_tabs->height(g, tw), m = 8 * dp;
    port_tabs->r = D2D1::RectF(r - 16 * dp + m - tw, row1 - th / 2, r - 16 * dp + m, row1 + th / 2);
    fw_row->r = D2D1::RectF(l, t + rh, r, t + 2 * rh);
    fw_row->enabled = fs.state != flash::RUNNING;
    float mw = mode_tabs->width(g), mh = mode_tabs->height(g, mw);
    mode_tabs->r = mode_known || mode_pending >= 0
        ? D2D1::RectF(r - 16 * dp + m - mw, row4 - mh / 2, r - 16 * dp + m, row4 + mh / 2)
        : D2D1::RectF(-1000, -1000, -900, -900);
    keys_row->r = D2D1::RectF(l, t + 4 * rh, r, t + 5 * rh);
    keys_row->enabled = !capturing && fs.state != flash::RUNNING && !keys_open;
    if (draw) {
        fw_row->paint(g);
        keys_row->paint(g);
        row_icon(l, row1, IC_CHIP, BLUE);
        g.text(L"板子", l + 58 * dp, row1, 15, g.pal.text);
        port_tabs->paint(g);
        separator(l, r, t + rh);
        row_icon(l, row2, IC_BOLT, ORANGE);
        g.text(L"固件", l + 58 * dp, row2, 15, g.pal.text);
        g.text(fwRight, r - 16 * dp, row2, 12, fwColor, 400, RIGHT);
        separator(l, r, t + rh * 2);
        row_icon(l, row3, IC_WAVE, GREEN);
        g.text(L"回报率", l + 58 * dp, row3, 15, g.pal.text);
        g.text(capturing ? fmt(L"鼠标 %d Hz · %d 帧/秒", mouse_hz, frames) : std::wstring(L"接管时显示"),
               r - 16 * dp, row3, 12, g.pal.sub, 400, RIGHT);
        separator(l, r, t + rh * 3);
        row_icon(l, row4, IC_PHONE, ORANGE);
        if (mode_sub.empty()) g.text(L"手机系统", l + 58 * dp, row4, 15, g.pal.text);
        else {
            g.text(L"手机系统", l + 58 * dp, row4 - 9 * dp, 15, g.pal.text);
            g.text(mode_sub, l + 58 * dp, row4 + 11 * dp, 12, mode_failed && mode_pending < 0 ? g.pal.warn : g.pal.sub);
        }
        if (mode_known || mode_pending >= 0) mode_tabs->paint(g);
        else g.text(st.board ? L"板子固件太旧" : L"接上板子后可切换", r - 16 * dp, row4, 12, g.pal.sub, 400, RIGHT);
        separator(l, r, t + rh * 4);
        row_icon(l, row5, IC_PC, GREEN);
        g.text(L"手机键位编辑", l + 58 * dp, row5 - 9 * dp, 15, g.pal.text);
        g.text(L"手机截图 · 电脑调键位", l + 58 * dp, row5 + 11 * dp, 12, g.pal.sub);
        g.icon(IC_CHEVRON, r - 18 * dp, row5, 16 * dp, g.pal.sub);
    }
    y = t + rh * 5 + 10 * dp;

    // ---------------- 高级设置（默认折叠）
    t = y;
    float headerH = 52 * dp;
    float bodyStart = t + headerH;
    float scaleH = scale_slider->height(g, r - l - 32 * dp);
    float sliderTop = bodyStart + 34 * dp;
    float rowA = sliderTop + scaleH - 6 * dp;
    float bodyBottom = rowA + 96 * dp;
    float cardB = adv_open ? bodyBottom : t + headerH;
    if (draw) g.fill_round(l, t, r, cardB, 24 * dp, g.pal.card);
    adv_row->r = D2D1::RectF(l, t, r, t + headerH);
    adv_row->enabled = !us.forced && !key_recording;
    if (!adv_open) {
        scale_slider->r = D2D1::RectF(-1000, -1000, -900, -900); scale_slider->enabled = false;
        block_switch->r = D2D1::RectF(-1000, -1000, -900, -900); block_switch->enabled = false;
        key_row->r = D2D1::RectF(-1000, -1000, -900, -900); key_row->enabled = false;
    } else {
        scale_slider->r = D2D1::RectF(l + 16 * dp - 20 * dp, sliderTop, r - 16 * dp + 20 * dp, sliderTop + scaleH);
        scale_slider->enabled = true;
        float sw_c = rowA + 24 * dp;
        float sww = block_switch->width(g), swh = block_switch->height(g, sww);
        block_switch->r = D2D1::RectF(r - 16 * dp + 10 * dp - sww, sw_c - swh / 2, r - 16 * dp + 10 * dp, sw_c + swh / 2);
        block_switch->enabled = true;
    }
    if (draw) {
        adv_row->paint(g);
        row_icon(l, t + headerH / 2, IC_GEAR, GRAY);
        g.text(L"高级设置", l + 58 * dp, t + headerH / 2 - 9 * dp, 15, g.pal.text);
        std::wstring summary = fmt(L"鼠标倍率 %.2f× · ", cfg_scale) + (cfg_block ? L"接管系统按键" : L"不接管系统按键");
        g.text(summary, l + 58 * dp, t + headerH / 2 + 11 * dp, 12, g.pal.sub);
        g.icon(IC_CHEVRON, r - 18 * dp, t + headerH / 2, 16 * dp, g.pal.sub);
        if (adv_open) {
            separator(l, r, bodyStart);
            row_icon(l, bodyStart + 26 * dp, IC_CURSOR, ORANGE);
            g.text(L"鼠标倍率", l + 58 * dp, bodyStart + 26 * dp, 15, g.pal.text);
            g.text(fmt(L"%.2f×", cfg_scale), r - 16 * dp, bodyStart + 26 * dp, 12, g.pal.sub, 400, RIGHT);
            scale_slider->paint(g);
            float sw_c = rowA + 24 * dp;
            float sww = block_switch->width(g), swh = block_switch->height(g, sww);
            block_switch->r = D2D1::RectF(r - 16 * dp + 10 * dp - sww, sw_c - swh / 2, r - 16 * dp + 10 * dp, sw_c + swh / 2);
            block_switch->enabled = true;
            row_icon(l, sw_c, IC_SHIELD, INDIGO);
            g.text(L"挡住系统按键", l + 58 * dp, sw_c - 9 * dp, 15, g.pal.text);
            g.text(L"Win 键、Alt+Tab 不会切走游戏", l + 58 * dp, sw_c + 11 * dp, 12, g.pal.sub);
            separator(l, r, rowA + 48 * dp);
            block_switch->paint(g);
            float key_c = rowA + 72 * dp;
            key_row->r = D2D1::RectF(l, rowA + 48 * dp, r, rowA + 96 * dp);
            key_row->enabled = true;
            row_icon(l, key_c, IC_KEYBOARD, key_recording ? BLUE : GRAY);
            std::wstring sub = key_recording ? L"按下新的组合键，Esc 取消"
                             : !hotkey_ok ? L"被别的程序占用，接管前要用滑动开始"
                             : L"点一下更改，也用来开始接管";
            g.text(L"结束接管", l + 58 * dp, key_c - 9 * dp, 15, g.pal.text);
            g.text(sub, l + 58 * dp, key_c + 11 * dp, 12, !key_recording && !hotkey_ok ? g.pal.warn : g.pal.sub);
            if (key_recording) g.text(L"等待按键…", r - 16 * dp, key_c, 13, BLUE, 600, RIGHT);
            else {
                auto caps_ = stop_key_caps();
                float x = r - 16 * dp + 6 * dp;
                for (int i = (int)caps_.size() - 1; i >= 0; i--) x = keycap(caps_[i], x - 6 * dp, key_c);
            }
        }
    }
    if (adv_open) {
        // 展开时也把控件位置算好，关闭后不再占位
        key_row->r = D2D1::RectF(l, rowA + 48 * dp, r, rowA + 96 * dp);
        key_row->enabled = true;
    }
    y = cardB + 10 * dp;

    // ---------------- 页脚
    float fh = 28 * dp;
    float footerY = fmaxf(y, H - bar_h() - fh - 8 * dp);
    help_row->r = D2D1::RectF(l, footerY, l + 150 * dp, footerY + fh);
    help_row->enabled = true;
    about_row->r = D2D1::RectF(r - 160 * dp, footerY, r, footerY + fh);
    about_row->enabled = true;
    if (draw) {
        help_row->paint(g);
        about_row->paint(g);
        g.fill_circle(l + 10 * dp, footerY + fh / 2, 8 * dp, g.pal.cell2);
        g.text(L"?", l + 10 * dp, footerY + fh / 2, 11, g.pal.sub, 600, CENTER);
        g.text(L"使用帮助", l + 24 * dp, footerY + fh / 2, 13, g.pal.sub);
        std::wstring ver = us.available ? L"有新版 " + us.version : std::wstring(L"个人版 ") + APP_VERSION;
        g.text(ver, r, footerY + fh / 2, 12, us.available ? g.pal.accent : g.pal.sub, 400, RIGHT);
    }
    return footerY + fh + 8 * dp;
}

// ================================================================ 更新页（一定要更新时取代整个画面）

static float paint_update(bool draw)
{
    float pad = 24 * dp, l = pad, r = W - pad, mid = W / 2.f, y = 36 * dp;
    bool loading = us.state == update::LOADING || us.state == update::RESTART, failed = us.state == update::FAILED;
    if (draw) {
        g.fill_round(mid - 38 * dp, y, mid + 38 * dp, y + 76 * dp, 20 * dp, BLUE);
        g.icon(IC_CLOUD, mid, y + 38 * dp, 44 * dp, 0xFFFFFFFF);
        g.text(us.forced ? L"请先更新程式" : L"有新版程式", mid, y + 110 * dp, 24, g.pal.text, 700, CENTER);
        g.text(L"目前 " APP_VERSION L"　→　最新 " + us.version, mid, y + 140 * dp, 14, g.pal.sub, 400, CENTER);
    }
    y += 164 * dp;
    if (!us.notes.empty()) {
        float h = g.para(us.notes, 0, 0, r - l - 40 * dp, 14, 0, false) + 32 * dp;
        if (draw) {
            g.fill_round(l, y, r, y + h, 26 * dp, g.pal.card);
            g.para(us.notes, l + 20 * dp, y + 16 * dp, r - l - 40 * dp, 14, g.pal.text);
        }
        y += h + 20 * dp;
    }
    if (loading && draw) {
        g.fill_round(l, y, r, y + 6 * dp, 3 * dp, g.pal.track);
        float w = (r - l) * (us.state == update::RESTART ? 1 : sat(us.fraction));
        if (w > .5f) g.fill_round(l, y, l + fmaxf(w, 6 * dp), y + 6 * dp, 3 * dp, g.pal.fill);
    }
    y += 20 * dp;
    update_go->enabled = !loading;
    update_go->label = us.state == update::RESTART ? std::wstring(L"正在重新打开…") : loading ? fmt(L"下载中 %d%%", (int)lroundf(us.fraction * 100)) : failed ? L"重试" : L"更新并重新打开";
    update_go->r = D2D1::RectF(l, y, r, y + 48 * dp);
    if (draw) update_go->paint(g);
    y += 60 * dp;
    update_web->label = us.quark ? L"用夸克网盘下载" : L"用浏览器下载";
    std::wstring code = update::url_code(), other = us.quark ? L"。\n也可以用夸克网盘下载，里面永远是最新版" + (code.empty() ? L"" : L"，提取码 " + code) : L"";
    y += g.para(failed ? us.error + other : L"从 GitHub Releases 下载，换好后会自己重新打开，设定都会保留。", l + 4 * dp, y, r - l - 8 * dp, 13, failed ? g.pal.danger : g.pal.sub, draw) + 12 * dp;
    float bw = 136 * dp, bh = 36 * dp;
    update_later->enabled = !us.forced && !loading;
    update_web->r = update_later->enabled ? D2D1::RectF(mid - bw - 4 * dp, y, mid - 4 * dp, y + bh) : D2D1::RectF(mid - bw / 2, y, mid + bw / 2, y + bh);
    update_later->r = D2D1::RectF(mid + 4 * dp, y, mid + 4 * dp + bw, y + bh);
    if (draw) { update_web->paint(g); if (update_later->enabled) update_later->paint(g); }
    y += bh + 24 * dp;
    y += g.para(APP_NOTICE, l + 4 * dp, y, r - l - 8 * dp, 13, g.pal.sub, draw);
    return y + 24 * dp;
}


// ================================================================ 标题列（自己画，不用 Windows 的）

static float bar_h() { return 52 * dp; }
static float page_ox(int p) { return roundf((p - page_pos.x) * W); }
static uint32_t alpha(uint32_t c, float a) { return (c & 0xFFFFFF) | (uint32_t)lroundf(((c >> 24) & 255) * sat(a)) << 24; }

static int cap_at(float x, float y)
{
    for (int i = 0; i < 2; i++)
        if (x >= caps[i].r.left && x <= caps[i].r.right && y >= caps[i].r.top && y <= caps[i].r.bottom) return i;
    return -1;
}

static void paint_bar()
{
    float bh = bar_h(), cy = bh / 2;
    g.fill_round(0, 0, (float)W, bh, 0, g.pal.bg);
    // 内容卷上来时才出现的细线（和 iOS 的导览列一样）
    float a = page == 2 ? sat(scrolls[2].x / (12 * dp)) : lerpf(sat(scrolls[0].x / (12 * dp)), sat(scrolls[1].x / (12 * dp)), sat(page_pos.x));
    if (a > .01f) g.line(0, bh - .5f, (float)W, bh - .5f, fmaxf(1, dp / 3), alpha(g.pal.line, a));
    uint32_t ink = win_active ? g.pal.text : g.pal.sub;
    g.text(APP_NAME, 18 * dp, cy, 14, ink, 600);
    float tw = page_tabs->width(g), th = page_tabs->height(g, tw);
    page_tabs->r = D2D1::RectF(roundf((W - tw) / 2), cy - th / 2, roundf((W - tw) / 2) + tw, cy + th / 2);
    page_tabs->enabled = !keys_open && page != 2;     // 更新页、手机键位页不能切走
    if (!keys_open && page != 2) page_tabs->paint(g);
    float rad = 14 * dp;
    for (int i = 0; i < 2; i++) {                // 0 缩小、1 关闭：平常只有记号，指上去才浮出圆底
        float cx = W - 14 * dp - rad - (1 - i) * (2 * rad + 6 * dp);
        caps[i].r = D2D1::RectF(cx - rad, cy - rad, cx + rad, cy + rad);
        float hv = sat(caps[i].hover.x), pr = sat(caps[i].press.x);
        uint32_t base = i == 1 ? 0xFFFF453A : g.pal.track;
        if (hv > .01f) g.fill_circle(cx, cy, rad * (1 - .1f * pr), alpha(i == 1 ? mix_argb(base, 0xFFD70015, pr) : mix_argb(base, g.pal.rowPress, pr), hv));
        g.icon(i ? IC_CLOSE : IC_MINUS, cx, cy, 20 * dp, i == 1 ? mix_argb(ink, 0xFFFFFFFF, hv) : ink);
    }
}

static void go_page(int k)
{
    if (k == 2) updateAutoPending = false;
    if (k == 2 || page == 2) { page_pos = Spring(); page_pos.x = (float)k; }   // 更新页直接换，不从别页滑过去
    page = k;
    if (k != 2) tabs_set(page_tabs, {L"控制", L"烧录"}, k);
    flash::Firmware fw;
    if (k == 1 && !flash::firmware(true, &fw) && !flash::loading()) { flist_tried = GetTickCount(); flash::load_list(hwnd, false); }
}

static const wchar_t *BROKEN_NEW = L"新版在这台电脑打不开，已经换回原本的版本，可以照常使用。";

// 更新状态变了、接管或烧录结束时：一定要更新就换到更新页。接管中、烧录中不打断，结束后才换
static void update_sync()
{
    us = update::state();
    if (!page_tabs) return;
    if (us.forced && page != 2 && !io::capturing() && flash::state().state != flash::RUNNING) {
        if (key_recording) record_key(false);
        trace("版本太旧，一定要更新到 %ls", us.version.c_str());
        go_page(2);
    } else if (!us.available && page == 2) go_page(0);
    else if (us.available && !us.forced && updateAutoPending && page != 2
             && !io::capturing() && flash::state().state != flash::RUNNING && !keys_open) {
        if (key_recording) record_key(false);
        trace("有新版本 %ls，自动打开更新页", us.version.c_str());
        go_page(2);
    }
}

// ================================================================ 烧录页

// 要烧哪个串口。自动：下载模式的 USB 口 → 回报状态的 S3-B → 唯一一个 CH34x／ESP32 串口
static bool flash_target(std::wstring *port, bool *rom, std::wstring *title, std::wstring *why)
{
    *rom = false;
    if (!fport_choice.empty()) {
        *port = fport_choice;
        for (auto &p : fports) if (p.name == fport_choice) *rom = p.rom;
        return true;
    }
    for (auto &p : fports) if (p.rom) { *port = p.name; *rom = true; return true; }
    if (fboard_b && st.board && !st.port.empty()) { *port = st.port; return true; }
    std::vector<std::wstring> c;
    for (auto &p : fports) if (p.likely && !(st.board && p.name == st.port)) c.push_back(p.name);
    if (c.size() == 1) { *port = c[0]; return true; }
    if (c.empty()) {
        *title = L"找不到板子";
        *why = !fboard_b && st.board ? L"现在只接著 S3-B（" + st.port + L"）。用 USB 线把 S3-A 的 COM 口接到电脑"
             : fboard_b ? L"用 USB 线把 S3-B 的 COM 口接到电脑" : L"用 USB 线把 S3-A 的 COM 口接到电脑";
    } else {
        *title = L"有好几个串口";
        *why = L"在下面的「串口」选要烧的那一个";
    }
    return false;
}

static std::wstring size_text(int n) { return n >= 1 << 20 ? fmt(L"%.1f MB", n / 1048576.0) : fmt(L"%d KB", n / 1024); }

// 进度卡：六个步骤的节点、总进度条、目前在做什么。没在烧录时收起来
struct FlashProgress : Widget {
    Spring show, line, bar, good, bad, pop[flash::STEPS];
    float clock = 0, h_full = 0;
    int last = flash::IDLE;
    flash::State s;

    float height(Gfx &g, float width) override {
        h_full = 136 * g.dp + g.para(s.detail, 0, 0, width - 40 * g.dp, 13, 0, false) + 18 * g.dp;
        return h_full * sat(show.x);
    }
    bool advance(float dt) override {
        s = fs;
        if (s.state == flash::RUNNING && last != flash::RUNNING) {   // 新的一次：从头开始，不要倒退动画
            line = bar = good = bad = Spring();
            for (Spring &p : pop) p = Spring();
        }
        last = s.state;
        bool on = s.state != flash::IDLE, m = false;
        m |= spring_step(show, on ? 1 : 0, 13, 1, dt);
        m |= spring_step(line, s.state == flash::DONE ? flash::STEPS - 1 : (float)s.step, 11, 1, dt);
        m |= spring_step(bar, flash::overall(s), 9, 1, dt);
        m |= spring_step(good, s.state == flash::DONE ? 1 : 0, 9, 1, dt);
        m |= spring_step(bad, s.state == flash::FAILED ? 1 : 0, 9, 1, dt);
        for (int i = 0; i < flash::STEPS; i++)
            m |= spring_step(pop[i], s.state == flash::DONE || (s.state != flash::IDLE && i < s.step) ? 1 : 0, 18, .5f, dt);
        if (s.state == flash::RUNNING) { clock += dt; m = true; }
        return m;
    }
    void paint(Gfx &g) override {
        float k = sat(show.x);
        if (k < .01f) return;
        float d = g.dp, l = r.left, t = r.top, rr = r.right, a = k * k;
        g.fill_round(l, t, rr, r.bottom, 26 * d, g.pal.card);
        g.dc->PushAxisAlignedClip(D2D1::RectF(l, t + g.oy, rr, r.bottom + g.oy), D2D1_ANTIALIAS_MODE_ALIASED);
        uint32_t tone = mix_argb(mix_argb(g.pal.fill, GREEN, good.x), 0xFFFF453A, bad.x);
        g.text(s.title, l + 20 * d, t + 28 * d, 16, alpha(g.pal.text, a), 600);
        g.text(fmt(L"%d%%", (int)lroundf(sat(bar.x) * 100)), rr - 20 * d, t + 28 * d, 15, alpha(g.pal.sub, a), 400, RIGHT);
        // 节点和连线
        float cy = t + 68 * d, x0 = l + 34 * d, step = (rr - l - 68 * d) / (flash::STEPS - 1), R = 11 * d;
        g.line(x0, cy, x0 + step * (flash::STEPS - 1), cy, 3 * d, alpha(g.pal.track, a));
        if (line.x > .01f) g.line(x0, cy, x0 + step * clampf(line.x, 0, flash::STEPS - 1), cy, 3 * d, alpha(tone, a));
        for (int i = 0; i < flash::STEPS; i++) {
            float x = x0 + step * i, p = pop[i].x;
            bool current = s.state != flash::DONE && i == s.step, failed = current && s.state == flash::FAILED;
            g.fill_circle(x, cy, R, alpha(g.pal.card, a));
            if (failed) {
                g.fill_circle(x, cy, R, alpha(0xFFFF453A, a));
                g.text(L"!", x, cy - .5f * d, 14, alpha(0xFFFFFFFF, a), 800, CENTER);
            } else if (p > .01f) {                          // 完成：弹出实心圆，勾画出来
                g.fill_circle(x, cy, R * fmaxf(0, p), alpha(tone, a));
                if (p > .4f) g.icon(IC_CHECK, x, cy, 15 * d * fminf(1.1f, p), alpha(0xFFFFFFFF, a * sat((p - .4f) / .4f)));
            } else if (current) {                           // 进行中：一圈往外扩的光晕
                float ph = fmodf(clock * 1.1f, 1);
                g.fill_circle(x, cy, R + 7 * d * ph, alpha(tone, a * .32f * (1 - ph)));
                g.fill_circle(x, cy, R, alpha(tone, a));
                g.fill_circle(x, cy, R - 3 * d, alpha(g.pal.card, a));
                g.fill_circle(x, cy, 3.5f * d, alpha(tone, a));
            } else {
                g.fill_circle(x, cy, R, alpha(g.pal.track, a));
                g.fill_circle(x, cy, R - 3 * d, alpha(g.pal.card, a));
            }
            bool lit = current || p > .5f;
            g.text(flash::STEP_NAMES[i], x, cy + 25 * d, 12, alpha(lit ? g.pal.text : g.pal.sub, a), lit ? 600 : 400, CENTER);
        }
        // 总进度条；擦除时没有进度可报，空的那段有一道光来回跑
        float bl = l + 20 * d, br = rr - 20 * d, by = t + 116 * d, bh = 6 * d;
        g.fill_round(bl, by, br, by + bh, bh / 2, alpha(g.pal.track, a));
        float fill = (br - bl) * sat(bar.x);
        if (s.indeterminate && s.state == flash::RUNNING) {
            float free = br - bl - fill, seg = fminf(free, 70 * d), u = .5f + .5f * sinf(clock * 3);
            if (seg > bh) g.fill_round(bl + fill + (free - seg) * u, by, bl + fill + (free - seg) * u + seg, by + bh, bh / 2, alpha(tone, a * .35f));
        }
        if (fill > .5f) g.fill_round(bl, by, bl + fmaxf(fill, bh), by + bh, bh / 2, alpha(tone, a));
        g.para(s.detail, l + 20 * d, t + 132 * d, rr - l - 40 * d, 13, alpha(s.state == flash::FAILED ? g.pal.danger : g.pal.sub, a));
        g.dc->PopAxisAlignedClip();
    }
};

// 说明：和设定页一样的折叠列，一次开一个，箭头转 90°、内文跟著高度淡入
struct Help : Widget {
    struct Item { std::wstring title, body; Spring open, press; float body_h = 0; };
    std::vector<Item> items;
    int opened = -1, held = -1;
    float rowh = 50;

    float height(Gfx &g, float width) override {
        rowh = 50 * g.dp;
        float h = 0;
        for (Item &it : items) {
            it.body_h = g.para(it.body, 0, 0, width - 40 * g.dp, 14, 0, false) + 16 * g.dp;
            h += rowh + it.body_h * sat(it.open.x);
        }
        return h;
    }
    bool advance(float dt) override {
        bool m = false;
        for (int i = 0; i < (int)items.size(); i++) {
            m |= spring_step(items[i].open, i == opened ? 1 : 0, 14, 1, dt);
            m |= spring_step(items[i].press, i == held ? 1 : 0, 30, 1, dt);
        }
        return m;
    }
    int at(float y) {
        float t = r.top;
        for (int i = 0; i < (int)items.size(); i++) {
            if (y >= t && y < t + rowh) return i;
            t += rowh + items[i].body_h * sat(items[i].open.x);
        }
        return -1;
    }
    bool down(float, float y, long) override { held = at(y); return held >= 0; }
    void move(float, float y, long) override { if (held >= 0 && at(y) != held) held = -1; }
    void up(float, float y, long) override {
        if (held >= 0 && at(y) == held) opened = opened == held ? -1 : held;
        held = -1;
    }
    void cancel() override { held = -1; }
    void paint(Gfx &g) override {
        float d = g.dp, l = r.left, rr = r.right, t = r.top, R = 26 * d;
        g.fill_round(l, r.top, rr, r.bottom, R, g.pal.card);
        int n = (int)items.size();
        for (int i = 0; i < n; i++) {
            Item &it = items[i];
            float o = sat(it.open.x), cy = t + rowh / 2;
            if (it.press.x > .01f) g.fill_round4(l, t, rr, t + rowh, i == 0 ? R : 0, i == n - 1 && o < .01f ? R : 0, alpha(g.pal.rowPress, it.press.x));
            g.text(it.title, l + 20 * d, cy, 16, g.pal.text);
            D2D1_MATRIX_3X2_F old;
            g.dc->GetTransform(&old);
            float ax = rr - 24 * d;
            g.dc->SetTransform(D2D1::Matrix3x2F::Rotation(90 * o, D2D1::Point2F(ax, cy + g.oy)) * old);
            g.icon(IC_CHEVRON, ax, cy, 16 * d, g.pal.ter);
            g.dc->SetTransform(old);
            float body = it.body_h * o;
            if (body > .5f) {
                g.dc->PushAxisAlignedClip(D2D1::RectF(l, t + rowh + g.oy, rr, t + rowh + body + g.oy), D2D1_ANTIALIAS_MODE_ALIASED);
                g.para(it.body, l + 20 * d, t + rowh - 4 * d + 6 * d * (1 - o), rr - l - 40 * d, 14, alpha(g.pal.sub, o * o));
                g.dc->PopAxisAlignedClip();
            }
            t += rowh + body;
            if (i + 1 < n) g.line(l + 20 * d, t, rr, t, fmaxf(1, d / 3), g.pal.line);
        }
    }
};

static void build_flash()
{
    fboard_tabs = make_tabs({L"S3-B", L"S3-A"}, 0, [](int k) { fboard_b = k == 0; flash::reset(); });   // 换了选项：收起上一次的结果
    fmode_tabs = make_tabs({L"自动", L"更新", L"全量"}, 0, [](int k) { fmode = k; flash::reset(); });
    fslide = make_slide(L"滑动开始烧录", L"正在烧录", L"烧录完成", false);
    fslide->confirm = [](Slide *s) {
        flash::Firmware fw;
        std::wstring port, title, why;
        bool rom = false;
        if (!flash::firmware(fboard_b, &fw) || !flash_target(&port, &rom, &title, &why)) { s->unlock(); return; }
        end_capture();
        trace("烧录 %s 到 %ls（方式 %d）", fw.id.c_str(), port.c_str(), fmode);
        flash::start(hwnd, fw, fboard_b, fmode, port, rom);
    };
    fslide->stop = [] { flash::reset(); fslide->unlock(); };
    fprogress = new FlashProgress();
    Help *h = new Help();
    h->items = {
        {L"开始使用", L"用 USB 线把板子的 COM 口（CH343 那个）接到电脑，选好板子和方式，滑到最右边。程式会自己让板子进入下载模式，不用按按键。烧录时控制页的连线会暂停，烧完板子重新开机，程式自动连回去。"},
        {L"S3-B 怎么烧", L"接 S3-B 的 COM 口就行，接手机的那条 USB 线可以不拔，烧完手机会重新连上。\n如果 COM 口没反应：按住 BOOT 键，把 S3-B 的 USB 口插到电脑再放开，板子会变成「下载模式的 USB 串口」，这里会自动找到它。"},
        {L"S3-A 怎么烧", L"S3-A 只能接 COM 口烧录。它的 USB 口是给键盘滑鼠用的，会往外供电，不要接到电脑或手机。\n两块板子都接著电脑时，在「串口」选 S3-A 的那一个。选错了也不怕：程式会先读板上的韧体，和选的板子不同就停下来，不会改动。"},
        {L"第一次烧录还是更新", L"「自动」会先比对板上的分区表和韧体名称：板上已经是这套韧体，就只写有变动的部分，键位、Wi-Fi 和设定都保留；第一次烧或分区不同，就整片写入。\n「更新」一定保留设定，板上不是这套韧体时会改用全量。「全量」整片重写，设定会清空，换板子用途或板子坏掉时用。"},
        {L"固件从哪里来", L"从 GitHub Releases 的固件库下载。下载后核对大小和 SHA-256，存在 %LOCALAPPDATA%\\CHY-keymapper，同一版不会重复下载。写入后会再读回校验，不一致会告诉你。"},
        {L"烧不进去时", L"串口打不开：关掉 Arduino、串口监视器这类占著串口的程式，或拔掉重插。\n板子没有进入下载模式：按住 BOOT、按一下 RST、放开 BOOT，再滑一次。\n找不到 COM 口：电脑要有 CH343 的驱动（Windows 10 以上通常会自己装）。"},
    };
    fhelp = h;
    pages[1] = {fboard_tabs, fport_tabs, fmode_tabs, fslide, fprogress, fhelp};
    page_tabs = make_tabs({L"控制", L"烧录"}, 0, [](int k) { go_page(k); });
    bar_widgets = {page_tabs};
}

// 烧录执行绪回报：完成时滑块变勾，失败时放开
static void flash_event()
{
    fs = flash::state();
    if (fs.state == fs_last) return;
    if (fs.state == flash::DONE) fslide->success();
    else if (fs.state == flash::FAILED || (fs.state == flash::IDLE && fslide->done())) fslide->unlock();
    if (fs.state != flash::RUNNING && fs_last == flash::RUNNING) refresh_ports();
    fs_last = fs.state;
}

static float paint_flash(bool draw)
{
    float pad = 16 * dp, l = pad, r = W - pad, y = 12 * dp;
    fs = flash::state();
    bool running = fs.state == flash::RUNNING;
    flash::Firmware fw;
    bool have_fw = flash::firmware(fboard_b, &fw), loading = flash::loading();
    if (!have_fw && !loading && GetTickCount() - flist_tried > 15000) {   // 读不到：15 秒后再试
        flist_tried = GetTickCount();
        flash::load_list(hwnd, true);
        loading = true;
    }
    std::wstring port, why_title, why;
    bool rom = false, have_port = flash_target(&port, &rom, &why_title, &why);
    const wchar_t *board = fboard_b ? L"S3-B" : L"S3-A";

    // ---------------- 状态
    std::wstring title, detail;
    uint32_t tile = BLUE;
    Icon ic = IC_BOLT;
    if (running) { title = std::wstring(L"正在烧录 ") + board; detail = L"不要拔线，也不要关掉程式。控制页的连线暂停到烧完为止。"; }
    else if (fs.state == flash::DONE) { title = fs.title; detail = fs.detail; tile = GREEN; ic = IC_CHECK; }
    else if (fs.state == flash::FAILED) { title = fs.title; detail = fs.detail; tile = 0xFFFF453A; ic = IC_CLOSE; }
    else if (!have_port) { title = why_title; detail = why; tile = ORANGE; ic = IC_PLUG; }
    else if (rom) { title = L"板子在下载模式"; detail = port + L" · 可以直接烧录"; }
    else {
        title = L"可以烧录";
        detail = (fboard_b && st.board && port == st.port ? L"S3-B 在 " : L"会用 ") + port;
        if (fboard_b && st.board && port == st.port) detail += L" · 板上 " + fw_name(st.fw) + (fw_old() ? L"，要更新" : L"，已是最新");
        detail += have_fw ? L" · 固件库 " + fw.version : loading ? std::wstring(L" · 正在读取固件库") : std::wstring(L" · 读不到固件库");
    }
    float dh = g.para(detail, l + 72 * dp, 0, r - l - 92 * dp, 13, 0, false);
    float card_t = y, card_b = y + fmaxf(92 * dp, 50 * dp + dh + 18 * dp);
    if (draw) {
        g.fill_round(l, card_t, r, card_b, 26 * dp, g.pal.card);
        g.fill_round(l + 16 * dp, card_t + 16 * dp, l + 60 * dp, card_t + 60 * dp, 12 * dp, tile);
        g.icon(ic, l + 38 * dp, card_t + 38 * dp, 26 * dp, 0xFFFFFFFF);
        g.text(title, l + 72 * dp, card_t + 33 * dp, 19, g.pal.text, 700);
        g.para(detail, l + 72 * dp, card_t + 50 * dp, r - l - 92 * dp, 13, fs.state == flash::FAILED ? g.pal.danger : g.pal.sub);
    }
    y = card_b;

    // ---------------- 固件
    if (draw) g.text(L"固件", l + 20 * dp, y + 30 * dp, 13, g.pal.sub);
    y += 44 * dp;
    float t = y, rowh = 52 * dp, m = 8 * dp;
    float rows[4] = {t + rowh / 2, t + rowh * 1.5f, t + rowh * 2.5f, t + rowh * 3.5f};
    Widget *tabs[3] = {fboard_tabs, fport_tabs, fmode_tabs};
    float tab_row[3] = {rows[0], rows[2], rows[3]};
    for (int i = 0; i < 3; i++) {
        float tw = tabs[i]->width(g), th = tabs[i]->height(g, tw);
        tabs[i]->r = D2D1::RectF(r - 16 * dp + m - tw, tab_row[i] - th / 2, r - 16 * dp + m, tab_row[i] + th / 2);
        tabs[i]->enabled = !running;
    }
    if (draw) {
        g.fill_round(l, t, r, t + rowh * 4, 26 * dp, g.pal.card);
        row_icon(l, rows[0], IC_CHIP, BLUE);
        g.text(L"板子", l + 58 * dp, rows[0], 16, g.pal.text);
        fboard_tabs->paint(g);
        separator(l, r, t + rowh);
        row_icon(l, rows[1], IC_CLOUD, INDIGO);
        std::wstring name = have_fw ? fw.name.substr(0, std::min(fw.name.find(L'（'), fw.name.find(L'('))) + L" · " + size_text(fw.size) : loading ? L"正在读取固件库…" : flash::list_error().empty() ? L"固件库里没有这块板子的固件" : flash::list_error();
        g.text(L"版本", l + 58 * dp, rows[1] - 9 * dp, 16, g.pal.text);
        g.text(name, l + 58 * dp, rows[1] + 11 * dp, 13, have_fw || loading ? g.pal.sub : g.pal.warn);
        if (have_fw) g.text(fw.version, r - 16 * dp, rows[1], 15, g.pal.sub, 400, RIGHT);
        separator(l, r, t + rowh * 2);
        row_icon(l, rows[2], IC_LINK, GREEN);
        if (fport_choice.empty()) {
            g.text(L"串口", l + 58 * dp, rows[2] - 9 * dp, 16, g.pal.text);
            g.text(have_port ? L"自动：" + port : L"自动：没找到", l + 58 * dp, rows[2] + 11 * dp, 13, have_port ? g.pal.sub : g.pal.warn);
        } else g.text(L"串口", l + 58 * dp, rows[2], 16, g.pal.text);
        fport_tabs->paint(g);
        separator(l, r, t + rowh * 3);
        row_icon(l, rows[3], IC_LAYERS, ORANGE);
        g.text(L"方式", l + 58 * dp, rows[3], 16, g.pal.text);
        fmode_tabs->paint(g);
    }
    y = t + rowh * 4 + 8 * dp;
    static const wchar_t *MODE_FOOT[3] = {
        L"自动：板上已经是这套韧体时只更新程式，键位和设定保留；第一次烧就整片写入。",
        L"更新：只写有变动的部分，键位和设定保留。板上不是这套韧体时会改用全量。",
        L"全量：整片重写，键位、Wi-Fi 和设定都会清空。"};
    std::wstring foot = std::wstring(fboard_b ? L"S3-B 接 COM 口烧录。" : L"S3-A 只能接 COM 口烧录，不要把它的 USB 口接到电脑。") + MODE_FOOT[fmode];
    y += g.para(foot, l + 20 * dp, y, r - l - 40 * dp, 13, fmode == flash::FULL ? g.pal.warn : g.pal.sub, draw);

    // ---------------- 滑动开始
    fslide->enabled = running || fslide->done() || (have_fw && have_port);
    fslide->set_labels(!have_fw ? (loading ? L"正在读取固件" : L"读不到固件") : !have_port ? L"先接上板子"
                       : fmode == flash::FULL ? L"滑动全量烧录" : L"滑动开始烧录",
                       L"正在烧录", L"烧录完成");
    y += 22 * dp;
    y += place(fslide, l - 16 * dp, y - 14 * dp, r - l + 32 * dp) - 28 * dp;
    if (draw) fslide->paint(g);
    std::wstring hint = running ? L"烧录中，完成后板子会自己重新开机。"
                      : fslide->done() ? L"点一下勾回到平常。"
                      : L"滑到最右边开始。烧录时会暂停控制页的连线，烧完自动连回。";
    y += 10 * dp;
    y += g.para(hint, l + 20 * dp, y, r - l - 40 * dp, 13, g.pal.sub, draw) + 4 * dp;

    // ---------------- 进度（烧录时展开）
    float gap = 12 * dp * sat(((FlashProgress *)fprogress)->show.x), ph = place(fprogress, l, y + gap, r - l);
    if (draw) fprogress->paint(g);
    y += ph + gap;

    // ---------------- 说明
    if (draw) g.text(L"说明", l + 20 * dp, y + 30 * dp, 13, g.pal.sub);
    y += 44 * dp;
    y += place(fhelp, l, y, r - l);
    if (draw) fhelp->paint(g);
    y += 8 * dp;
    y += g.para(L"固件来自 GitHub Releases。烧录的记录在 %TEMP%\\keymapper-pc.log。", l + 20 * dp, y, r - l - 40 * dp, 13, g.pal.sub, draw);
    return y + 24 * dp;
}

// ================================================================ 一帧

static DWORD last_frame;

static bool advance()
{
    DWORD now = GetTickCount();
    float dt = last_frame ? fminf((now - last_frame) / 1000.f, 1 / 24.f) : 1 / 60.f;
    if (dt <= 0) dt = 1 / 240.f;
    bool moving = false;
    for (Widget *w : bar_widgets) moving |= w->advance(dt);
    for (auto &list : pages) for (Widget *w : list) moving |= w->advance(dt);
    if (keys_open) for (Widget *w : k_widgets) moving |= w->advance(dt);
    for (CapButton &c : caps) {
        moving |= spring_step(c.hover, c.hot || c.down ? 1 : 0, 28, 1, dt);
        moving |= spring_step(c.press, c.hot && c.down ? 1 : 0, 34, 1, dt);
    }
    moving |= spring_step(page_pos, (float)page, 16, 1, dt);
    for (int p = 0; p < 3; p++) {
        scroll_targets[p] = clampf(scroll_targets[p], 0, fmaxf(0, content_hs[p] - (H - bar_h())));
        moving |= spring_step(scrolls[p], scroll_targets[p], 22, 1, dt);
    }
    last_frame = moving ? now : 0;
    return moving;
}

static bool render()
{
    if (!swap || W <= 0 || H <= 0) return false;
    bool moving = advance();
    g.dp = dp;
    g.pal = Palette::make(dark);
    g.begin(dc);
    if (keys_open) keys_refresh();
    dc->SetTarget(scene_bmp);
    dc->BeginDraw();
    dc->Clear(D2D1::ColorF(((g.pal.bg >> 16) & 255) / 255.f, ((g.pal.bg >> 8) & 255) / 255.f, (g.pal.bg & 255) / 255.f));
    float bh = bar_h();
    if (keys_open) {
        g.ox = g.oy = 0;
        g.clip_top = 0;
        dc->SetTransform(D2D1::Matrix3x2F::Identity());
        paint_keys(true);
    } else {
        for (int p = 0; p < 3; p++) {                // 换页时两页并排滑动；看不到的那页不画
            float ox = page_ox(p);
            if (fabsf(ox) >= W) continue;
            g.ox = ox;
            g.oy = bh - roundf(scrolls[p].x);
            g.clip_top = bh;
            dc->SetTransform(D2D1::Matrix3x2F::Translation(ox, 0));
            content_hs[p] = p == 2 ? paint_update(true) : p ? paint_flash(true) : paint_scene(true);
        }
    }
    dc->SetTransform(D2D1::Matrix3x2F::Identity());
    g.ox = g.oy = g.clip_top = 0;
    paint_bar();
    dc->EndDraw();
    ctx->CopyResource(back_tex, scene_tex);
    draw_lenses();
    dc->SetTarget(back_bmp);
    dc->BeginDraw();
    fallback_lenses();
    for (auto &f : g.overs) f();
    if (io::capturing()) {                       // 接管中：画面盖一层淡淡的主色，提醒游标被锁住了
        dc->FillRectangle(D2D1::RectF(0, 0, (float)W, 3 * dp), g.brush(g.pal.fill));
    }
    dc->EndDraw();
    swap->Present(1, 0);
    return moving;
}

static bool animating;
static void kick() { if (!animating) { animating = true; last_frame = 0; } }

/** 按键代码 → 手机 Keys.name() 的显示名。 */
static std::wstring key_name(int code)
{
    if (code <= 0) return L"未设置";
    if (code >= 0x04 && code <= 0x1D) return std::wstring(1, (wchar_t)(L'A' + code - 0x04));
    if (code >= 0x1E && code <= 0x27) {
        int d = (code - 0x1E + 1) % 10;
        return std::to_wstring(d);
    }
    if (code >= 0x3A && code <= 0x45) return fmt(L"F%d", code - 0x39);
    switch (code) {
    case 0xF0: return L"左键";
    case 0xF1: return L"右键";
    case 0xF2: return L"中键";
    case 0xF3: return L"侧键后";
    case 0xF4: return L"侧键前";
    case 0xF5: return L"滚轮上";
    case 0xF6: return L"滚轮下";
    case 0xE0: return L"左Ctrl";
    case 0xE1: return L"左Shift";
    case 0xE2: return L"左Alt";
    case 0xE3: return L"左Win";
    case 0xE4: return L"右Ctrl";
    case 0xE5: return L"右Shift";
    case 0xE6: return L"右Alt";
    case 0xE7: return L"右Win";
    default: break;
    }
    static const wchar_t *NAMES[] = {
        L"Enter", L"Esc", L"退格", L"Tab", L"空格", L"-", L"=", L"[", L"]", L"\\", L"#", L";", L"'", L"`", L",", L".", L"/", L"Caps",
        L"Ins", L"Home", L"PgUp", L"Del", L"End", L"PgDn", L"→", L"←", L"↓", L"↑"
    };
    if (code >= 0x28 && code <= 0x39) return NAMES[code - 0x28];
    if (code >= 0x49 && code <= 0x52) return NAMES[0x3A - 0x28 + code - 0x49];
    return fmt(L"0x%02X", code);
}

static keyedit::Node *sel_node()
{
    return k_sel_kind == KS_NODE && k_sel >= 0 && k_sel < (int)k_edit.nodes.size() ? &k_edit.nodes[k_sel] : nullptr;
}

static bool key_binding_active() { return keys_open && (k_bind_node >= 0 || k_bind_joy >= 0 || k_bind_toggle); }

static void cancel_key_binding()
{
    k_bind_node = k_bind_joy = -1;
    k_bind_toggle = 0;
    k_note.clear();
}

static void push_undo()
{
    if (k_undo.size() >= 40) k_undo.erase(k_undo.begin());
    k_undo.push_back(k_edit);
}

static void apply_key_binding(int code)
{
    if (code <= 0) return;
    if (k_bind_node >= 0 && k_bind_node < (int)k_edit.nodes.size()) {
        push_undo();
        keyedit::Node &n = k_edit.nodes[k_bind_node];
        n.code = code;
        n.label = key_name(code);
        k_note.clear();
        k_bind_node = k_bind_joy = -1;
        k_bind_toggle = 0;
        kick();
    } else if (k_bind_joy >= 0 && k_bind_joy < 4) {
        push_undo();
        k_edit.joyCodes[k_bind_joy] = code;
        k_note.clear();
        k_bind_node = k_bind_joy = -1;
        k_bind_toggle = 0;
        kick();
    } else if (k_bind_toggle) {
        push_undo();
        k_edit.toggleCode = code;
        k_note.clear();
        k_bind_node = k_bind_joy = -1;
        k_bind_toggle = 0;
        kick();
    }
}

static void add_node_of_type(int type)
{
    if (!keys_open || !k_state.connected) return;
    if (k_edit.nodes.size() >= (size_t)keyedit::MAX_NODES) {
        k_note = L"最多 40 个按键";
        kick();
        return;
    }
    push_undo();
    keyedit::Node n;
    n.type = type;
    n.code = 0;
    n.x = .5f; n.y = .5f; n.x2 = .6f; n.y2 = .5f;
    n.label = key_name(0);
    k_edit.nodes.push_back(n);
    k_sel_kind = KS_NODE;
    k_sel = (int)k_edit.nodes.size() - 1;
    k_bind_node = k_bind_joy = -1;
    k_bind_toggle = 0;
    k_note = L"已添加按键，点「按键」绑定键值";
    kick();
}

static void undo_edit()
{
    if (k_undo.empty()) return;
    k_edit = k_undo.back();
    k_undo.pop_back();
    k_sel_kind = KS_NONE;
    k_sel = -1;
    k_bind_node = k_bind_joy = -1;
    k_bind_toggle = 0;
    k_note.clear();
    kick();
}

static void set_joy_radius(float r)
{
    float sy = k_edit.joyY - k_edit.joyR * k_edit.sprintReach;
    if (k_edit.sprintOn && k_edit.sprintSize == 0) k_edit.sprintSize = k_edit.joyR * .49f;
    k_edit.joyR = clampf(r, .04f, .4f);
    if (k_edit.sprintOn) k_edit.sprintReach = clampf((k_edit.joyY - sy) / k_edit.joyR, 1.1f, 8.f);
}

static void fit_joy_range()
{
    float rx = k_edit.profileW > 0 ? k_edit.joyR * k_edit.profileH / k_edit.profileW : 0;
    if (k_edit.joyX >= k_edit.joyRangeX && k_edit.joyX <= k_edit.joyRangeX + k_edit.joyRangeW &&
        k_edit.joyY >= k_edit.joyRangeY && k_edit.joyY <= k_edit.joyRangeY + k_edit.joyRangeH) return;
    k_edit.joyRangeW = fminf(1, rx * 4);
    k_edit.joyRangeH = fminf(1, k_edit.joyR * 4);
    k_edit.joyRangeX = clampf(k_edit.joyX - k_edit.joyRangeW / 2, 0, 1 - k_edit.joyRangeW);
    k_edit.joyRangeY = clampf(k_edit.joyY - k_edit.joyRangeH / 2, 0, 1 - k_edit.joyRangeH);
}

static void build_key_widgets()
{
    k_sx = new KeySlider; k_sy = new KeySlider; k_sc = new KeySlider; k_menu = new KeySlider;
    for (int i = 0; i < 3; i++) { k_seg[i] = new KeySegment; k_sw[i] = new KeySwitch; }
    for (int i = 0; i < 5; i++) k_keyfield[i] = new KeyField;
    const wchar_t *TOOL[] = {L"整体", L"按键", L"滑动", L"多功能", L"背包", L"轮盘", L"视角", L"游标", L"撤销"};
    for (int i = 0; i < 9; i++) { k_tb[i] = new Tap; k_tb[i]->label = TOOL[i]; }
    k_tb[0]->click = [] { k_sel_kind = KS_NONE; k_sel = -1; cancel_key_binding(); kick(); };
    k_tb[1]->click = [] { add_node_of_type(keyedit::HOLD); };
    k_tb[2]->click = [] { add_node_of_type(keyedit::SWIPE); };
    k_tb[3]->click = [] { add_node_of_type(keyedit::MENU); };
    k_tb[4]->click = [] { add_node_of_type(keyedit::BAG); };
    k_tb[5]->click = [] {
        if (!k_edit.joyOn) { push_undo(); k_edit.joyOn = true; }
        k_sel_kind = KS_JOY; k_sel = -1; cancel_key_binding(); kick();
    };
    k_tb[6]->click = [] {
        if (!k_edit.lookOn) { push_undo(); k_edit.lookOn = true; }
        k_sel_kind = KS_LOOK; k_sel = -1; cancel_key_binding(); kick();
    };
    k_tb[7]->click = [] { k_sel_kind = KS_CURSOR; k_sel = -1; cancel_key_binding(); kick(); };
    k_tb[8]->click = [] { undo_edit(); };
    k_delete = new Tap;
    k_canvas = new KeyCanvas;
    k_allow = new Tap; k_allow->label = L"允许"; k_allow->filled = true;
    k_allow->click = [] { keyedit::accept(); };
    k_deny = new Tap; k_deny->label = L"拒绝";
    k_deny->click = [] { keyedit::reject(); };
    k_save = new Tap; k_save->label = L"保存并发送到手机"; k_save->filled = true;
    k_save->click = [] {
        if (key_binding_active()) { cancel_key_binding(); kick(); return; }
        if (k_state.connected && !k_state.syncBusy) keyedit::send_profile(k_edit);
    };
    k_back = new Tap; k_back->label = L"返回";
    k_back->click = [] { close_keys(); };
    k_widgets = {k_tb[0], k_tb[1], k_tb[2], k_tb[3], k_tb[4], k_tb[5], k_tb[6], k_tb[7], k_tb[8],
                 k_sx, k_sy, k_sc, k_menu, k_seg[0], k_seg[1], k_seg[2], k_sw[0], k_sw[1], k_sw[2],
                 k_keyfield[0], k_keyfield[1], k_keyfield[2], k_keyfield[3], k_keyfield[4], k_delete,
                 k_allow, k_deny, k_save, k_back, k_canvas};
}

static void keys_refresh()
{
    if (!keys_open) return;
    keyedit::State s = keyedit::snapshot();
    if (!s.connected) {
        if (k_was_connected) {
            k_prof_rev = k_shot_rev = -1;
            k_edit = keyedit::Profile();
            k_sel = k_drag_node = k_menu_sel = -1;
            k_sel_kind = KS_NONE;
            k_bind_node = k_bind_joy = -1;
            k_bind_toggle = 0;
            k_undo.clear();
            k_note.clear();
            k_drag_second = false;
            k_drag_kind = KD_NONE;
            k_drag_undo = false;
            k_insp_scroll = 0; k_insp_max = 0;
            k_insp_sel_kind = -1; k_insp_sel_index = -1;
            if (k_bmp) { k_bmp->Release(); k_bmp = nullptr; }
            k_decode_failed = false;
        }
        k_was_connected = false;
        k_state = s;
        return;
    }
    k_was_connected = true;
    if (s.profileRev != k_prof_rev) {
        k_prof_rev = s.profileRev;
        k_edit = static_cast<const keyedit::Profile &>(s);
        k_sel = -1; k_menu_sel = -1; k_drag_node = -1; k_drag_second = false;
        k_sel_kind = k_edit.nodes.empty() ? KS_NONE : KS_NODE;   // 新资料进来时先选中第一个按键
        k_sel = k_edit.nodes.empty() ? -1 : 0;
        k_drag_kind = KD_NONE;
        k_drag_undo = false;
        k_bind_node = k_bind_joy = -1;
        k_bind_toggle = 0;
        k_undo.clear();
        k_note.clear();
        k_insp_scroll = 0; k_insp_max = 0;
        k_insp_sel_kind = -1; k_insp_sel_index = -1;
    }
    if (s.imageRev != k_shot_rev) {
        k_shot_rev = s.imageRev;
        if (k_bmp) { k_bmp->Release(); k_bmp = nullptr; }
        k_decode_failed = false;
        if (s.image && !s.image->empty()) {
            k_bmp = decode_image(g.dc, *s.image);
            if (!k_bmp) k_decode_failed = true;
        }
    }
    k_state = s;
}

static void open_keys()
{
    if (keys_open || io::capturing() || flash::state().state == flash::RUNNING || us.forced) return;
    GetWindowRect(hwnd, &keys_prev_rect);
    keys_open = true;
    k_prof_rev = k_shot_rev = -1;
    k_was_connected = false;
    k_sel = k_drag_node = k_menu_sel = -1;
    k_sel_kind = KS_NONE;
    k_bind_node = k_bind_joy = -1;
    k_bind_toggle = 0;
    k_undo.clear();
    k_note.clear();
    k_drag_second = false;
    k_drag_kind = KD_NONE;
    k_drag_undo = false;
    k_insp_scroll = 0; k_insp_max = 0;
    k_insp_sel_kind = -1; k_insp_sel_index = -1;
    if (k_bmp) { k_bmp->Release(); k_bmp = nullptr; }
    k_edit = keyedit::Profile();
    k_state = keyedit::State();
    if (page_tabs) page_tabs->enabled = false;
    keyedit::start(hwnd);
    HMONITOR mon = MonitorFromWindow(hwnd, MONITOR_DEFAULTTONEAREST);
    MONITORINFO mi = {sizeof mi};
    GetMonitorInfoW(mon, &mi);
    float ww = (float)(mi.rcWork.right - mi.rcWork.left), wh = (float)(mi.rcWork.bottom - mi.rcWork.top);
    float tw = fminf(1160 * dp, ww - 40 * dp), th = fminf(860 * dp, wh - 60 * dp);
    tw = fmaxf(tw, 760 * dp); th = fmaxf(th, 560 * dp);
    tw = fminf(tw, ww); th = fminf(th, wh);
    int x = mi.rcWork.left + (int)((ww - tw) / 2), y = mi.rcWork.top + (int)((wh - th) / 2);
    SetWindowPos(hwnd, nullptr, x, y, (int)lroundf(tw), (int)lroundf(th), SWP_NOZORDER | SWP_NOACTIVATE);
    kick();
}

static void close_keys()
{
    if (!keys_open) return;
    keyedit::stop();
    keys_open = false;
    if (k_bmp) { k_bmp->Release(); k_bmp = nullptr; }
    k_state = keyedit::State();
    k_drag_node = -1;
    if (page_tabs) page_tabs->enabled = page != 2;
    SetWindowPos(hwnd, nullptr, keys_prev_rect.left, keys_prev_rect.top,
                 keys_prev_rect.right - keys_prev_rect.left, keys_prev_rect.bottom - keys_prev_rect.top,
                 SWP_NOZORDER | SWP_NOACTIVATE);
    update_sync();
    kick();
}

static float paint_keys(bool draw)
{
    if (!keys_open) return 0;
    float pad = 16 * dp, top = bar_h() + 10 * dp, l = pad, r = W - pad;
    float headH = 34 * dp;
    if (draw) g.text(L"手机键位编辑", l, top + 8 * dp, 22, g.pal.text, 700);
    k_back->r = D2D1::RectF(r - 74 * dp, top - 2 * dp, r, top + 28 * dp);
    k_back->enabled = true;
    if (draw) k_back->paint(g);

    bool canEdit = k_state.connected && k_prof_rev > 0 && !k_state.syncBusy && !k_state.waiting;
    float tbTop = top + headH + 4 * dp, tbH = 34 * dp;
    float tbGap = 8 * dp, tbW = (r - l - tbGap * 8) / 9;
    for (int i = 0; i < 9; i++) {
        float x = l + i * (tbW + tbGap);
        k_tb[i]->r = D2D1::RectF(x, tbTop, x + tbW, tbTop + tbH);
        k_tb[i]->filled = (i == 0 && k_sel_kind == KS_NONE) || (i == 5 && k_sel_kind == KS_JOY)
                        || (i == 6 && k_sel_kind == KS_LOOK) || (i == 7 && k_sel_kind == KS_CURSOR);
        k_tb[i]->enabled = canEdit && (i != 8 || !k_undo.empty());
        if (draw) k_tb[i]->paint(g);
    }

    float contentTop = tbTop + tbH + 8 * dp, bottom = H - pad;
    float saveTop = bottom - 56 * dp;
    float panelW = fminf(360 * dp, (W - 2 * pad) * .44f);
    if (panelW < 300 * dp) panelW = 300 * dp;
    float gap = 16 * dp;
    float canvasW = W - 2 * pad - panelW - gap;
    if (canvasW < 260 * dp) { canvasW = 260 * dp; panelW = W - 2 * pad - canvasW - gap; }
    float panelX = l + canvasW + gap;
    if (draw) g.fill_round(panelX, contentTop, r, bottom, 20 * dp, g.pal.card);
    k_canvas->r = D2D1::RectF(l, contentTop, l + canvasW, bottom);
    k_canvas->enabled = canEdit && k_bmp != nullptr;
    if (draw) k_canvas->paint(g);

    float sx = panelX + 16 * dp, sw = panelW - 32 * dp, y = contentTop + 14 * dp;
    KeySlider *sl[4] = {k_sx, k_sy, k_sc, k_menu};
    KeySegment *seg[3] = {k_seg[0], k_seg[1], k_seg[2]};
    KeySwitch *swi[3] = {k_sw[0], k_sw[1], k_sw[2]};
    KeyField *kfs[5] = {k_keyfield[0], k_keyfield[1], k_keyfield[2], k_keyfield[3], k_keyfield[4]};
    D2D1_RECT_F hidden = D2D1::RectF(-1000, -1000, -900, -900);
    for (KeySlider *w : sl) { w->enabled = false; w->r = hidden; }
    for (KeySegment *w : seg) { w->enabled = false; w->r = hidden; }
    for (KeySwitch *w : swi) { w->enabled = false; w->r = hidden; }
    for (KeyField *w : kfs) { w->enabled = false; w->r = hidden; }
    k_delete->enabled = false;
    k_delete->r = hidden;
    k_allow->enabled = k_deny->enabled = false;
    k_allow->r = hidden;
    k_deny->r = hidden;

    if (k_state.waiting) {
        if (draw) {
            g.text(L"手机请求连接", sx, y + 9 * dp, 15, g.pal.text, 650);
            g.text(k_state.phone.empty() ? L"手机" : k_state.phone, sx, y + 29 * dp, 12, g.pal.sub);
        }
        y += 46 * dp;
        float bw = (sw - 8 * dp) / 2;
        k_allow->r = D2D1::RectF(sx, y, sx + bw, y + 34 * dp);
        k_deny->r = D2D1::RectF(sx + bw + 8 * dp, y, sx + sw, y + 34 * dp);
        k_allow->enabled = k_deny->enabled = true;
        if (draw) { k_allow->paint(g); k_deny->paint(g); }
        y += 42 * dp;
    } else if (k_state.connected) {
        std::wstring head = L"已连接手机";
        if (!k_state.phone.empty()) head += L" · " + k_state.phone;
        if (draw) {
            g.text(head, sx, y + 8 * dp, 15, g.pal.text, 650);
        }
        y += 26 * dp;
        if (k_prof_rev > 0) {
            y += g.para(L"游戏：" + k_state.gameName + fmt(L" · %d 个按键", (int)k_edit.nodes.size()), sx, y, sw, 12, g.pal.sub, draw) + 1 * dp;
            std::wstring shot = k_state.imageW > 0
                ? fmt(L"截图 %d × %d · %s", k_state.imageW, k_state.imageH, k_state.imageW >= k_state.imageH ? L"横屏" : L"竖屏")
                : L"等待手机发送截图…";
            if (k_state.screenW > 0) shot += fmt(L"　手机 %d × %d", k_state.screenW, k_state.screenH);
            y += g.para(shot, sx, y, sw, 12, g.pal.sub, draw) + 1 * dp;
        }
    } else {
        if (draw) {
            g.text(L"等待手机发送", sx, y + 8 * dp, 15, g.pal.text, 650);
        }
        y += 28 * dp;
        y += g.para(L"先在手机上截图，或从相册选图，再点「发送最新截图」/「从相册选图」。", sx, y, sw, 12, g.pal.sub, draw) + 2 * dp;
    }

    if (k_state.connected || k_state.waiting) {
        std::wstring status = !k_state.syncText.empty() ? k_state.syncText : k_state.error;
        if (!status.empty()) {
            y += g.para(status, sx, y, sw, 12, k_state.syncOk ? g.pal.good : (k_state.error.empty() ? g.pal.sub : g.pal.warn), draw) + 1 * dp;
        }
    }
    if (!k_note.empty()) {
        y += g.para(k_note, sx, y, sw, 12, key_binding_active() ? g.pal.accent : g.pal.sub, draw) + 1 * dp;
    }

    if (k_sel_kind != k_insp_sel_kind || k_sel != k_insp_sel_index) {
        k_insp_scroll = 0;
        k_insp_sel_kind = k_sel_kind;
        k_insp_sel_index = k_sel;
    }
    float inspTop = y;
    float inspBottom = fmaxf(inspTop, saveTop - 8 * dp);
    k_insp_view = D2D1::RectF(sx, inspTop, sx + sw, inspBottom);
    if (draw) g.dc->PushAxisAlignedClip(k_insp_view, D2D1_ANTIALIAS_MODE_PER_PRIMITIVE);
    y = inspTop - k_insp_scroll;
    auto inside = [&](float top, float bottom) {
        return top >= inspTop - .5f && bottom <= inspBottom + .5f;
    };

    int slN = 0, segN = 0, swiN = 0, kfsN = 0;
    auto place_slider = [&](const std::wstring &name, float lo, float hi, bool log, int decimals,
                            const std::wstring &suffix, float value, std::function<void(float)> set) {
        if (slN >= 4) return;
        KeySlider *w = sl[slN++];
        w->name = name;
        w->lo = lo; w->hi = hi; w->log = log;
        w->decimals = decimals; w->suffix = suffix;
        w->set = std::move(set);
        w->begin = [] { push_undo(); };
        w->setValue(value);
        w->r = D2D1::RectF(sx, y, sx + sw, y + 52 * dp);
        w->enabled = canEdit && inside(w->r.top, w->r.bottom);
        if (draw) w->paint(g);
        y += 52 * dp;
    };
    auto place_segment = [&](const std::wstring &name, std::vector<std::wstring> options, int selected, std::function<void(int)> pick) {
        if (segN >= 3) return;
        KeySegment *w = seg[segN++];
        w->name = name;
        w->options = std::move(options);
        w->selected = selected;
        w->pick = std::move(pick);
        w->r = D2D1::RectF(sx, y, sx + sw, y + 64 * dp);
        w->enabled = canEdit && inside(w->r.top, w->r.bottom);
        if (draw) w->paint(g);
        y += 64 * dp;
    };
    auto place_switch = [&](const std::wstring &name, bool value, std::function<void(bool)> set) {
        if (swiN >= 3) return;
        KeySwitch *w = swi[swiN++];
        w->name = name;
        w->value = value;
        w->set = std::move(set);
        w->r = D2D1::RectF(sx, y, sx + sw, y + 42 * dp);
        w->enabled = canEdit && inside(w->r.top, w->r.bottom);
        if (draw) w->paint(g);
        y += 42 * dp;
    };
    auto place_keyfield = [&](const std::wstring &label, std::function<void()> click) {
        if (kfsN >= 5) return;
        KeyField *w = kfs[kfsN++];
        w->label = label;
        w->click = std::move(click);
        w->r = D2D1::RectF(sx, y, sx + sw, y + 36 * dp);
        w->enabled = canEdit && inside(w->r.top, w->r.bottom);
        if (draw) w->paint(g);
        y += 40 * dp;
    };
    auto place_action = [&](const std::wstring &label, std::function<void()> click) {
        k_delete->label = label;
        k_delete->click = std::move(click);
        k_delete->filled = false;
        k_delete->r = D2D1::RectF(sx, y, sx + sw, y + 36 * dp);
        k_delete->enabled = canEdit && inside(k_delete->r.top, k_delete->r.bottom);
        if (draw) k_delete->paint(g);
        y += 40 * dp;
    };

    const std::vector<std::wstring> TYPES = {L"按住", L"切换", L"滑动", L"多功能", L"背包"};
    const std::vector<std::wstring> HOLD_MODES = {L"按住", L"点后按住", L"连点", L"放开才点"};
    if (k_prof_rev > 0) {
        if (draw) g.line(sx, y + 2 * dp, sx + sw, y + 2 * dp, fmaxf(1, dp / 3), g.pal.line);
        y += 12 * dp;
        if (k_sel_kind == KS_NODE && sel_node() != nullptr) {
            int idx = k_sel;
            keyedit::Node &n = k_edit.nodes[idx];
            if (draw) g.text(L"按键", sx, y + 10 * dp, 15, g.pal.text, 650);
            y += 26 * dp;
            std::wstring kn = n.label.empty() ? key_name(n.code) : n.label;
            bool bind = k_bind_node == idx;
            place_keyfield(bind ? L"按键：按新键…" : L"按键：" + kn, [idx] {
                k_bind_node = idx; k_bind_joy = -1; k_bind_toggle = 0;
                k_note = L"按键盘或鼠标键绑定，点底部「取消绑定」取消";
                kick();
            });
            place_segment(L"触发方式", TYPES, clampf((float)n.type - 1, 0, 4), [idx](int k) {
                push_undo();
                if (idx < (int)k_edit.nodes.size()) k_edit.nodes[idx].type = k + 1;
                kick();
            });
            if (n.type == keyedit::HOLD && n.code != 0xF5 && n.code != 0xF6) {
                place_segment(L"按下后", HOLD_MODES, n.mode, [idx](int k) {
                    push_undo();
                    if (idx < (int)k_edit.nodes.size()) k_edit.nodes[idx].mode = k;
                    kick();
                });
                if (n.mode == keyedit::MODE_REPEAT) {
                    place_slider(L"连点间隔", 45, 1000, true, 0, L" ms", (float)n.repeatMs, [idx](float v) {
                        if (idx < (int)k_edit.nodes.size()) k_edit.nodes[idx].repeatMs = (int)lroundf(v);
                    });
                }
                if (n.mode != keyedit::MODE_TAP_RELEASE) {
                    place_slider(L"按住多久才生效", 0, 1000, false, 0, L" ms", (float)n.holdMs, [idx](float v) {
                        if (idx < (int)k_edit.nodes.size()) k_edit.nodes[idx].holdMs = (int)(lroundf(v / 10) * 10);
                    });
                }
            }
            if (n.type == keyedit::BAG) {
                place_segment(L"打开方式", {L"按一下切换", L"按住打开"}, n.bagHold ? 1 : 0, [idx](int k) {
                    push_undo();
                    if (idx < (int)k_edit.nodes.size()) k_edit.nodes[idx].bagHold = k == 1;
                    kick();
                });
            }
            if (n.type == keyedit::MENU) {
                place_slider(L"选单半径", 5, 100, false, 1, L"%", n.menuR * 100, [idx](float v) {
                    if (idx < (int)k_edit.nodes.size()) k_edit.nodes[idx].menuR = v / 100;
                });
                place_slider(L"选单灵敏度", .2f, 5, true, 2, L"", n.menuSens, [idx](float v) {
                    if (idx < (int)k_edit.nodes.size()) k_edit.nodes[idx].menuSens = v;
                });
            }
            if (k_edit.joyOn && k_edit.sprintOn && k_edit.sprintToggle) {
                place_switch(L"按下时取消奔跑", n.stopRun, [idx](bool v) {
                    push_undo();
                    if (idx < (int)k_edit.nodes.size()) k_edit.nodes[idx].stopRun = v;
                    kick();
                });
            }
            place_slider(L"按键大小", 2, 30, false, 1, L"%", n.size * 100, [idx](float v) {
                if (idx < (int)k_edit.nodes.size()) k_edit.nodes[idx].size = v / 100;
            });
            place_slider(L"落点随机范围", 1, 30, false, 0, L" px", (float)n.radius, [idx](float v) {
                if (idx < (int)k_edit.nodes.size()) k_edit.nodes[idx].radius = (int)lroundf(v);
            });
            place_action(L"删除这个按键", [idx] {
                push_undo();
                if (idx < (int)k_edit.nodes.size()) k_edit.nodes.erase(k_edit.nodes.begin() + idx);
                k_sel_kind = KS_NONE; k_sel = -1;
                cancel_key_binding();
                kick();
            });
        } else if (k_sel_kind == KS_JOY) {
            if (draw) g.text(L"移动轮盘", sx, y + 10 * dp, 15, g.pal.text, 650);
            y += 26 * dp;
            const wchar_t *dir[4] = {L"上", L"左", L"下", L"右"};
            for (int i = 0; i < 4; i++) {
                bool bind = k_bind_joy == i;
                std::wstring label = std::wstring(dir[i]) + L"：" + (bind ? L"按新键…" : key_name(k_edit.joyCodes[i]));
                place_keyfield(label, [i] {
                    k_bind_joy = i; k_bind_node = -1; k_bind_toggle = 0;
                    k_note = L"按键盘或鼠标键绑定，点底部「取消绑定」取消";
                    kick();
                });
            }
            place_slider(L"轮盘大小", 4, 40, false, 1, L"%", k_edit.joyR * 100, [](float v) { set_joy_radius(v / 100); });
            place_switch(L"Shift 奔跑", k_edit.sprintOn, [](bool v) { push_undo(); k_edit.sprintOn = v; kick(); });
            if (k_edit.sprintOn) {
                place_segment(L"奔跑方式", {L"按住 Shift", L"按一下切换"}, k_edit.sprintToggle ? 1 : 0, [](int k) {
                    push_undo(); k_edit.sprintToggle = k == 1; kick();
                });
                place_slider(L"奔跑钮距离", 1.1f, 8, false, 2, L"×", k_edit.sprintReach, [](float v) { k_edit.sprintReach = v; });
                place_slider(L"奔跑钮大小", 2, 30, false, 1, L"%", k_edit.sprintSize > 0 ? k_edit.sprintSize * 100 : k_edit.joyR * 49, [](float v) {
                    k_edit.sprintSize = v / 100;
                });
                place_slider(L"奔跑时斜向角度", 0, 80, false, 0, L"°", (float)k_edit.sprintAngle, [](float v) {
                    k_edit.sprintAngle = (int)lroundf(v);
                });
            }
            place_switch(L"轮盘位置随机", k_edit.joyRangeOn, [](bool v) {
                push_undo(); k_edit.joyRangeOn = v; if (v) fit_joy_range(); kick();
            });
            place_action(L"移除移动轮盘", [] {
                push_undo();
                k_edit.joyOn = false;
                k_sel_kind = KS_NONE; k_sel = -1;
                cancel_key_binding();
                kick();
            });
        } else if (k_sel_kind == KS_LOOK) {
            if (draw) g.text(L"视角", sx, y + 10 * dp, 15, g.pal.text, 650);
            y += 26 * dp;
            place_slider(L"水平灵敏度", .05f, 10, true, 2, L"", k_edit.sensX, [](float v) { k_edit.sensX = v; });
            place_slider(L"垂直灵敏度", .05f, 10, true, 2, L"", k_edit.sensY, [](float v) { k_edit.sensY = v; });
            place_segment(L"手指滑到视角区边缘时", {L"单指", L"双指接力", L"单指稳定"}, std::max(0, std::min(2, k_edit.lookMode)), [](int k) {
                push_undo(); k_edit.lookMode = k; kick();
            });
            int at = 0;
            for (int i = 0; i < 4; i++) if (TOUCH_MS[i] == k_edit.touchMs) at = i;
            place_segment(L"触控回报率（次/秒）", {L"1000", L"500", L"250", L"125"}, at, [](int k) {
                push_undo(); k_edit.touchMs = TOUCH_MS[k]; kick();
            });
            place_action(L"移除视角区域", [] {
                push_undo();
                k_edit.lookOn = false;
                k_sel_kind = KS_NONE; k_sel = -1;
                cancel_key_binding();
                kick();
            });
        } else if (k_sel_kind == KS_CURSOR) {
            if (draw) g.text(L"游标", sx, y + 10 * dp, 15, g.pal.text, 650);
            y += 26 * dp;
            place_slider(L"游标灵敏度", .3f, 3.5f, true, 2, L"", k_edit.cursorSens, [](float v) { k_edit.cursorSens = v; });
            if (draw) y += g.para(L"1.00 = 鼠标移动多少，光标就在画面上走多少像素。位置可在画面中拖动十字；显示/隐藏键在「整体」里设置。", sx, y, sw, 12, g.pal.sub, true) + 2 * dp;
            place_action(L"放回画面中心", [] {
                push_undo(); k_edit.cursorX = k_edit.cursorY = .5f; kick();
            });
        } else {
            if (draw) g.text(L"整体", sx, y + 10 * dp, 15, g.pal.text, 650);
            y += 26 * dp;
            if (draw) y += g.para(L"点画面上的按键、轮盘、视角或游标开始编辑；也可以用上方按钮添加按键。", sx, y, sw, 12, g.pal.sub, true) + 2 * dp;
            bool bind = k_bind_toggle != 0;
            place_keyfield(bind ? L"显示/隐藏游标：按新键…" : L"显示/隐藏游标：" + key_name(k_edit.toggleCode), [] {
                k_bind_node = k_bind_joy = -1;
                k_bind_toggle = 1;
                k_note = L"按键盘或鼠标键绑定，点底部「取消绑定」取消";
                kick();
            });
            place_switch(L"按住才显示游标", k_edit.cursorHold, [](bool v) {
                push_undo(); k_edit.cursorHold = v; kick();
            });
            if (draw) {
                std::wstring s = k_edit.cursorHold ? L"按住「" + key_name(k_edit.toggleCode) + L"」显示游戏游标，放开就隐藏。"
                                                    : L"按「" + key_name(k_edit.toggleCode) + L"」显示游戏游标，再按一次隐藏。";
                y += g.para(s, sx, y, sw, 12, g.pal.sub, true) + 2 * dp;
            }
        }
    }

    if (draw) g.dc->PopAxisAlignedClip();
    float viewportH = fmaxf(0, inspBottom - inspTop);
    float contentH = y - (inspTop - k_insp_scroll);
    k_insp_max = fmaxf(0, contentH - viewportH);
    k_insp_scroll = clampf(k_insp_scroll, 0, k_insp_max);
    if (draw && viewportH > 0 && k_insp_max > .5f) {
        float totalH = viewportH + k_insp_max;
        float thumbH = fmaxf(24 * dp, viewportH * viewportH / fmaxf(1, totalH));
        float travel = fmaxf(0, viewportH - thumbH);
        float ty = inspTop + (k_insp_scroll / k_insp_max) * travel;
        float barX = sx + sw + 6 * dp;
        g.fill_round(barX, inspTop, barX + 4 * dp, inspBottom, 2 * dp, g.pal.track);
        g.fill_round(barX, ty, barX + 4 * dp, ty + thumbH, 2 * dp, g.pal.accent);
    }

    k_save->r = D2D1::RectF(sx, saveTop, sx + sw, saveTop + 42 * dp);
    k_save->enabled = canEdit || key_binding_active();
    k_save->label = key_binding_active() ? L"取消绑定"
                    : k_state.syncBusy ? L"正在同步到手机…" : L"保存并发送到手机";
    if (draw) k_save->paint(g);
    return y;
}

// ================================================================ 主题、DPI

static bool system_dark()
{
    DWORD v = 1, size = sizeof v;
    RegGetValueW(HKEY_CURRENT_USER, L"Software\\Microsoft\\Windows\\CurrentVersion\\Themes\\Personalize", L"AppsUseLightTheme", RRF_RT_REG_DWORD, nullptr, &v, &size);
    return v == 0;
}

static void apply_theme()
{
    dark = false;                                    // 方案 A：固定浅色
    BOOL d = FALSE;
    DwmSetWindowAttribute(hwnd, 20, &d, sizeof d);   // DWMWA_USE_IMMERSIVE_DARK_MODE
    int corner = 2;                                    // DWMWA_WINDOW_CORNER_PREFERENCE = 圆角（Windows 11）
    DwmSetWindowAttribute(hwnd, 33, &corner, sizeof corner);
}

static float client_width() { return 480 * dp; }

// ================================================================ 视窗讯息

static float content_y(LPARAM l) { return GET_Y_LPARAM(l) - bar_h() + roundf(scrolls[page].x); }
static float content_x(LPARAM l) { return GET_X_LPARAM(l) - page_ox(page); }
static float px(LPARAM l) { return keys_open ? (float)GET_X_LPARAM(l) : active_bar ? (float)GET_X_LPARAM(l) : content_x(l); }
static float py(LPARAM l) { return keys_open ? (float)GET_Y_LPARAM(l) : active_bar ? (float)GET_Y_LPARAM(l) : content_y(l); }

static Widget *hit(const std::vector<Widget *> &list, float x, float y)
{
    for (Widget *w : list)
        if (w->enabled && x >= w->r.left && x <= w->r.right && y >= w->r.top && y <= w->r.bottom) return w;
    return nullptr;
}

static void hover_caps(int k)
{
    for (int i = 0; i < 2; i++)
        if (caps[i].hot != (i == k)) { caps[i].hot = i == k; kick(); }
}

static LRESULT CALLBACK proc(HWND h, UINT msg, WPARAM wp, LPARAM lp)
{
    switch (msg) {
    case WM_SIZE:
        W = LOWORD(lp);
        H = HIWORD(lp);
        if (swap && W > 0 && H > 0) {
            release_targets();
            swap->ResizeBuffers(0, W, H, DXGI_FORMAT_UNKNOWN, 0);
            make_targets();
            render();
        }
        return 0;
    case WM_PAINT:
        ValidateRect(h, nullptr);
        if (render()) kick();
        return 0;
    case WM_ERASEBKGND:
        return 1;
    case WM_NCCALCSIZE:                          // 整个视窗都是内容：不要 Windows 的标题列和边框（阴影和圆角由 DWM 画）
        if (wp) {
            if (IsZoomed(h)) {
                NCCALCSIZE_PARAMS *p = (NCCALCSIZE_PARAMS *)lp;
                int f = GetSystemMetrics(SM_CYFRAME) + GetSystemMetrics(SM_CXPADDEDBORDER);
                InflateRect(&p->rgrc[0], -f, -f);
            }
            return 0;
        }
        break;
    case WM_NCHITTEST: {                         // 标题列空白处可以拖；上下缘可以拉高度
        POINT p = {GET_X_LPARAM(lp), GET_Y_LPARAM(lp)};
        ScreenToClient(h, &p);
        float e = 6 * dp;
        if (!IsZoomed(h) && !io::capturing()) {
            if (p.y < e) return HTTOP;
            if (p.y >= H - e) return HTBOTTOM;
        }
        if (p.y < bar_h() && !io::capturing() && cap_at((float)p.x, (float)p.y) < 0 && !hit(bar_widgets, (float)p.x, (float)p.y)) return HTCAPTION;
        return HTCLIENT;
    }
    case WM_NCACTIVATE:                          // 不让 Windows 重画非内容区；标题字跟著变淡
        win_active = wp != FALSE;
        kick();
        return DefWindowProcW(h, msg, wp, -1);
    case WM_GETMINMAXINFO: {
        MINMAXINFO *m = (MINMAXINFO *)lp;
        if (keys_open) {
            HMONITOR mon = MonitorFromWindow(h, MONITOR_DEFAULTTONEAREST);
            MONITORINFO mi = {sizeof mi};
            GetMonitorInfoW(mon, &mi);
            m->ptMinTrackSize.x = (LONG)(720 * dp);
            m->ptMinTrackSize.y = (LONG)(560 * dp);
            m->ptMaxTrackSize.x = (LONG)(mi.rcWork.right - mi.rcWork.left);
            m->ptMaxTrackSize.y = (LONG)(mi.rcWork.bottom - mi.rcWork.top);
        } else {
            m->ptMinTrackSize.x = m->ptMaxTrackSize.x = (LONG)client_width();
            m->ptMinTrackSize.y = (LONG)(360 * dp);
        }
        return 0;
    }
    case WM_CLOSE:
        if (flash::state().state == flash::RUNNING &&
            MessageBoxW(h, L"正在烧录。现在关掉，板子会停在写了一半的状态，要重新烧录才能用。\n\n确定要关闭吗？", APP_NAME,
                        MB_YESNO | MB_ICONWARNING | MB_DEFBUTTON2) != IDYES)
            return 0;
        break;
    case WM_DPICHANGED: {
        dp = HIWORD(wp) / 96.f;
        RECT *r = (RECT *)lp;
        SetWindowPos(h, nullptr, r->left, r->top, r->right - r->left, r->bottom - r->top, SWP_NOZORDER | SWP_NOACTIVATE);
        kick();
        return 0;
    }
    case WM_SETTINGCHANGE:
        if (lp && !wcscmp((const wchar_t *)lp, L"ImmersiveColorSet")) { apply_theme(); kick(); }
        return 0;
    case WM_SETCURSOR:
        if (io::capturing() && LOWORD(lp) == HTCLIENT) { SetCursor(nullptr); return TRUE; }
        break;
    case WM_LBUTTONDOWN: {
        if (io::capturing()) return 0;
        float x = (float)GET_X_LPARAM(lp), y = (float)GET_Y_LPARAM(lp);
        if (key_binding_active()) {
            bool cancel_button = k_save && k_save->enabled && k_save->label == L"取消绑定"
                && x >= k_save->r.left && x <= k_save->r.right && y >= k_save->r.top && y <= k_save->r.bottom;
            if (!cancel_button) { apply_key_binding(0xF0); return 0; }
        }
        int c = cap_at(x, y);
        if (c >= 0) { caps[c].down = true; SetCapture(h); kick(); return 0; }
        if (keys_open) {
            if (y < bar_h()) return 0;
            active_bar = false;
            Widget *w = hit(k_widgets, x, y);
            if (w && w->down(x, y, GetMessageTime())) { active = w; SetCapture(h); kick(); }
            return 0;
        }
        active_bar = y < bar_h();
        x = px(lp);
        y = py(lp);
        Widget *w = hit(active_bar ? bar_widgets : pages[page], x, y);
        if (w && w->down(x, y, GetMessageTime())) { active = w; SetCapture(h); kick(); }
        return 0;
    }
    case WM_RBUTTONDOWN:
        if (key_binding_active()) { apply_key_binding(0xF1); return 0; }
        break;
    case WM_MBUTTONDOWN:
        if (key_binding_active()) { apply_key_binding(0xF2); return 0; }
        break;
    case WM_XBUTTONDOWN:
        if (key_binding_active()) {
            apply_key_binding((HIWORD(wp) == XBUTTON2) ? 0xF4 : 0xF3);
            return 0;
        }
        break;
    case WM_MOUSEMOVE:
        if (!mouse_tracking) {
            TRACKMOUSEEVENT t = {sizeof t, TME_LEAVE, h, 0};
            mouse_tracking = TrackMouseEvent(&t);
        }
        hover_caps(io::capturing() ? -1 : cap_at((float)GET_X_LPARAM(lp), (float)GET_Y_LPARAM(lp)));
        if (active) { active->move(px(lp), py(lp), GetMessageTime()); kick(); }
        return 0;
    case WM_MOUSELEAVE:
        mouse_tracking = false;
        hover_caps(-1);
        return 0;
    case WM_LBUTTONUP:
        for (int i = 0; i < 2; i++) {
            if (!caps[i].down) continue;
            caps[i].down = false;
            ReleaseCapture();
            kick();
            if (cap_at((float)GET_X_LPARAM(lp), (float)GET_Y_LPARAM(lp)) == i) {
                hover_caps(-1);
                if (i == 0) ShowWindow(h, SW_MINIMIZE);
                else PostMessageW(h, WM_CLOSE, 0, 0);
            }
            return 0;
        }
        if (active) {
            Widget *w = active;
            active = nullptr;
            ReleaseCapture();
            w->up(px(lp), py(lp), GetMessageTime());
            kick();
        }
        return 0;
    case WM_CAPTURECHANGED:
        for (CapButton &c : caps) c.down = false;
        if (active) { active->cancel(); active = nullptr; }
        kick();
        return 0;
    case WM_MOUSEWHEEL: {
        if (io::capturing()) return 0;
        if (key_binding_active()) {
            apply_key_binding(GET_WHEEL_DELTA_WPARAM(wp) > 0 ? 0xF5 : 0xF6);
            return 0;
        }
        if (keys_open) {
            POINT p = {GET_X_LPARAM(lp), GET_Y_LPARAM(lp)};
            ScreenToClient(h, &p);
            float delta = GET_WHEEL_DELTA_WPARAM(wp) / (float)WHEEL_DELTA;
            if (k_insp_max > .5f && p.x >= k_insp_view.left - 20 * dp && p.x <= k_insp_view.right + 20 * dp
                    && p.y >= k_insp_view.top - 40 * dp && p.y <= k_insp_view.bottom + 12 * dp) {
                k_insp_scroll = clampf(k_insp_scroll - delta * 64 * dp, 0, k_insp_max);
                kick();
            }
            return 0;
        }
        POINT p = {GET_X_LPARAM(lp), GET_Y_LPARAM(lp)};
        ScreenToClient(h, &p);
        float delta = GET_WHEEL_DELTA_WPARAM(wp) / (float)WHEEL_DELTA;
        Widget *w = p.y >= bar_h() ? hit(pages[page], p.x - page_ox(page), p.y - bar_h() + roundf(scrolls[page].x)) : nullptr;
        if (w && w == scale_slider) w->wheel(delta);
        else scroll_targets[page] -= delta * 80 * dp;
        kick();
        return 0;
    }
    case WM_KEYDOWN:
    case WM_SYSKEYDOWN:
        if (key_binding_active()) {
            unsigned scan = (unsigned)((lp >> 16) & 0xFF);
            bool ext = (lp & (1 << 24)) != 0;
            uint8_t code = io::hid_code((unsigned)wp, scan, ext);
            if (code) apply_key_binding(code);
            return 0;
        }
        if (!key_recording) break;
        if (wp == VK_SHIFT || wp == VK_CONTROL || wp == VK_MENU || wp == VK_LWIN || wp == VK_RWIN ||
            wp == VK_CAPITAL || wp == VK_NUMLOCK || wp == VK_SCROLL) return 0;   // 修饰键：等主键
        {
            unsigned mods = (GetKeyState(VK_CONTROL) < 0 ? MOD_CONTROL : 0) | (GetKeyState(VK_MENU) < 0 ? MOD_ALT : 0) |
                            (GetKeyState(VK_SHIFT) < 0 ? MOD_SHIFT : 0) | (GetKeyState(VK_LWIN) < 0 || GetKeyState(VK_RWIN) < 0 ? MOD_WIN : 0);
            if (wp == VK_ESCAPE && !mods) { record_key(false); kick(); return 0; }   // 取消，保留原本的
            if (wp <= 0xFF) {
                cfg_stop_mods = mods;
                cfg_stop_vk = (unsigned)wp;
                save_settings();
                trace("结束接管改成 mods=%u vk=%u", mods, (unsigned)wp);
            }
            key_recorded_at = GetTickCount();
            record_key(false);
            kick();
        }
        return 0;
    case WM_SYSKEYUP:                            // 录制中或刚录完放开 Alt：别打开系统选单
        if (key_recording || GetTickCount() - key_recorded_at < 1500) return 0;
        break;
    case WM_ACTIVATE:
        if (LOWORD(wp) == WA_INACTIVE) {         // 切到别的视窗：结束接管、取消录制
            end_capture();
            if (key_recording) record_key(false);
            kick();
        }
        return 0;
    case WM_TIMER:
        if (wp == 1) update::tick();
        if (wp == 1) kick();                     // 每 0.5 秒更新回报率
        if (wp == 2 && io::capturing()) {        // 接管中：确认还在前景，游标还锁著
            if (GetForegroundWindow() != h) end_capture();
            else {
                RECT rc;
                GetClientRect(h, &rc);
                POINT c = {rc.right / 2, rc.bottom / 2};
                ClientToScreen(h, &c);
                RECT clip = {c.x, c.y, c.x + 1, c.y + 1};
                ClipCursor(&clip);
            }
        }
        return 0;
    case WM_HOTKEY:                              // 没在接管时按结束接管的组合键：自己滑到底
        if (!io::capturing()) {
            ShowWindow(h, SW_RESTORE);
            SetForegroundWindow(h);
            if (us.forced) { update_sync(); kick(); return 0; }
            if (page != 0) go_page(0);
            slide->slide_to_end();
            kick();
        }
        return 0;
    case WM_IO_STOP:
        end_capture();
        kick();
        return 0;
    case WM_IO_STATUS:
        st = io::status();
        kick();
        return 0;
    case WM_FLASH:
        flash_event();
        update_sync();
        kick();
        return 0;
    case WM_UPDATE:
        update_sync();
        if (us.state == update::RESTART) {
            if (update::relaunch()) DestroyWindow(h);
            else MessageBoxW(h, BROKEN_NEW, APP_NAME, MB_ICONINFORMATION);
        }
        kick();
        return 0;
    case WM_KEYEDIT:
        if (keys_open) kick();
        return 0;
    case WM_DEVICECHANGE:
        if (wp == DBT_DEVNODES_CHANGED) { refresh_ports(); kick(); }
        return TRUE;
    case WM_DESTROY:
        end_capture();
        if (keys_open) { keyedit::stop(); keys_open = false; }
        PostQuitMessage(0);
        return 0;
    }
    return DefWindowProcW(h, msg, wp, lp);
}

int WINAPI WinMain(HINSTANCE inst, HINSTANCE, LPSTR, int show)
{
    GetTempPathW(MAX_PATH, log_path);
    wcscat(log_path, L"keymapper-pc.log");
    DeleteFileW(log_path);
    SetUnhandledExceptionFilter(crashed);
    OSVERSIONINFOW ver = {sizeof ver};
    typedef LONG(WINAPI * VerFn)(OSVERSIONINFOW *);
    VerFn rtl_ver = (VerFn)GetProcAddress(GetModuleHandleW(L"ntdll.dll"), "RtlGetVersion");
    if (rtl_ver) rtl_ver(&ver);
    trace("神映 %ls 启动，Windows %lu.%lu.%lu", APP_VERSION, ver.dwMajorVersion, ver.dwMinorVersion, ver.dwBuildNumber);
    bool went_back = update::after_restart(GetCommandLineW());
    HANDLE one = CreateMutexW(nullptr, TRUE, L"CHYKeymapperPC");
    if (GetLastError() == ERROR_ALREADY_EXISTS) {   // 已经开著：叫出原本的视窗；找不到视窗（上次卡住了）就照常启动
        HWND w = FindWindowW(L"CHYKeymapperPC", nullptr);
        if (w) { trace("已经开著，叫出原本的视窗"); ShowWindow(w, SW_RESTORE); SetForegroundWindow(w); return 0; }
        trace("有另一个执行个体但找不到视窗，照常启动");
    }
    typedef BOOL(WINAPI * AwareFn)(HANDLE);         // Windows 10 1703 以上
    AwareFn aware = (AwareFn)GetProcAddress(GetModuleHandleW(L"user32.dll"), "SetProcessDpiAwarenessContext");
    if (!aware || !aware((HANDLE)-4)) SetProcessDPIAware();   // -4 = DPI_AWARENESS_CONTEXT_PER_MONITOR_AWARE_V2
    CoInitializeEx(nullptr, COINIT_APARTMENTTHREADED);
    load_settings();

    WNDCLASSEXW wc = {sizeof wc};
    wc.style = CS_HREDRAW | CS_VREDRAW;
    wc.lpfnWndProc = proc;
    wc.hInstance = inst;
    wc.hCursor = LoadCursor(nullptr, IDC_ARROW);
    wc.hIcon = LoadIconW(inst, MAKEINTRESOURCEW(1));
    wc.hIconSm = wc.hIcon;
    wc.lpszClassName = L"CHYKeymapperPC";
    RegisterClassExW(&wc);

    POINT origin = {0, 0};
    HMONITOR mon = MonitorFromPoint(origin, MONITOR_DEFAULTTOPRIMARY);
    UINT dpx = 96, dpy = 96;
    typedef HRESULT(WINAPI * GetDpiFn)(HMONITOR, int, UINT *, UINT *);
    HMODULE shcore = LoadLibraryW(L"shcore.dll");
    GetDpiFn get_dpi = shcore ? (GetDpiFn)GetProcAddress(shcore, "GetDpiForMonitor") : nullptr;
    if (get_dpi) get_dpi(mon, 0, &dpx, &dpy);
    dp = dpx / 96.f;
    MONITORINFO mi = {sizeof mi};
    GetMonitorInfoW(mon, &mi);
    float work_h = (float)(mi.rcWork.bottom - mi.rcWork.top);
    RECT r = {0, 0, (LONG)client_width(), (LONG)fminf(660 * dp, work_h - 80 * dp)};
    hwnd = CreateWindowExW(0, wc.lpszClassName, APP_NAME, WS_OVERLAPPEDWINDOW & ~WS_MAXIMIZEBOX, CW_USEDEFAULT, CW_USEDEFAULT,
                           r.right - r.left, r.bottom - r.top, nullptr, nullptr, inst, nullptr);
    trace("视窗 %p，缩放 %.2f", (void *)hwnd, dp);
    apply_theme();
    MARGINS frame = {0, 0, 0, 1};                    // 留一条给 DWM：没有标题列也有阴影
    DwmExtendFrameIntoClientArea(hwnd, &frame);
    SetWindowPos(hwnd, nullptr, 0, 0, 0, 0, SWP_FRAMECHANGED | SWP_NOMOVE | SWP_NOSIZE | SWP_NOZORDER | SWP_NOACTIVATE);
    if (!init_gpu()) {
        trace("建立 Direct3D 失败");
        MessageBoxW(hwnd, L"这台电脑无法建立 Direct3D 11 绘图装置，程式无法执行。", APP_NAME, MB_ICONERROR);
        return 1;
    }
    RECT cr;
    GetClientRect(hwnd, &cr);
    W = cr.right;
    H = cr.bottom;
    trace("绘图装置就绪，著色器%s", vs && ps ? "可用" : "不可用");
    make_targets();
    build_widgets();
    build_flash();
    trace("控件就绪");
    io::set_port(cfg_port);
    io::set_scale(cfg_scale);
    io::set_block_system(cfg_block);
    io::start(hwnd);
    register_hotkey();
    SetTimer(hwnd, 1, 500, nullptr);
    update::start(hwnd);
    update_sync();
    ShowWindow(hwnd, show);
    trace("视窗已显示");
    kick();
    if (went_back) MessageBoxW(hwnd, BROKEN_NEW, APP_NAME, MB_ICONINFORMATION);

    MSG m;
    while (true) {
        if (animating) {
            while (PeekMessageW(&m, nullptr, 0, 0, PM_REMOVE)) {
                if (m.message == WM_QUIT) goto done;
                TranslateMessage(&m);
                DispatchMessageW(&m);
            }
            animating = render();
        } else {
            if (GetMessageW(&m, nullptr, 0, 0) <= 0) break;
            TranslateMessage(&m);
            DispatchMessageW(&m);
        }
    }
done:
    keyedit::stop();
    if (k_bmp) { k_bmp->Release(); k_bmp = nullptr; }
    io::stop();
    ReleaseMutex(one);
    CloseHandle(one);
    update::watch();
    return 0;
}
