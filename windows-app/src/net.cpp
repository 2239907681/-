#include "net.h"
#include <winhttp.h>
#include <bcrypt.h>
#include <shlobj.h>

std::wstring wide(const std::string &s)
{
    if (s.empty()) return L"";
    int n = MultiByteToWideChar(CP_UTF8, 0, s.data(), (int)s.size(), nullptr, 0);
    std::wstring w(n, 0);
    MultiByteToWideChar(CP_UTF8, 0, s.data(), (int)s.size(), &w[0], n);
    return w;
}

std::wstring cache_dir()
{
    wchar_t base[MAX_PATH];
    if (FAILED(SHGetFolderPathW(nullptr, CSIDL_LOCAL_APPDATA, nullptr, 0, base))) GetTempPathW(MAX_PATH, base);
    std::wstring d = std::wstring(base) + L"\\CHY-keymapper";
    CreateDirectoryW(d.c_str(), nullptr);
    return d;
}

static std::string hash_hex(const wchar_t *alg, const uint8_t *d, size_t n)
{
    BCRYPT_ALG_HANDLE a = nullptr;
    BCRYPT_HASH_HANDLE h = nullptr;
    uint8_t out[32];
    DWORD len = 0, got = 0;
    std::string hex;
    if (BCryptOpenAlgorithmProvider(&a, alg, nullptr, 0) == 0) {
        BCryptGetProperty(a, BCRYPT_HASH_LENGTH, (PUCHAR)&len, sizeof len, &got, 0);
        if (len <= sizeof out && BCryptCreateHash(a, &h, nullptr, 0, nullptr, 0, 0) == 0) {
            BCryptHashData(h, (PUCHAR)d, (ULONG)n, 0);
            BCryptFinishHash(h, out, len, 0);
            BCryptDestroyHash(h);
            char b[3];
            for (DWORD i = 0; i < len; i++) { snprintf(b, 3, "%02x", out[i]); hex += b; }
        }
        BCryptCloseAlgorithmProvider(a, 0);
    }
    return hex;
}

std::string md5(const uint8_t *d, size_t n) { return hash_hex(BCRYPT_MD5_ALGORITHM, d, n); }
std::string sha256(const std::vector<uint8_t> &d) { return hash_hex(BCRYPT_SHA256_ALGORITHM, d.data(), d.size()); }

static const wchar_t *HOST = L"github.com";

static std::wstring header(HINTERNET r, DWORD what)
{
    wchar_t b[128] = {};
    DWORD n = sizeof b - sizeof *b;
    return WinHttpQueryHeaders(r, what, nullptr, b, &n, nullptr) ? std::wstring(b) : std::wstring();
}

// 要一次，接在 out 後面（out 裡已經有的不重下）。回傳 HTTP 狀態碼，0 = 連不上；full = 這次有沒有收完
static DWORD get_once(const std::wstring &path, std::vector<uint8_t> &out, std::function<void(long long, long long)> &progress, long long expect, bool &full)
{
    full = false;
    HINTERNET s = WinHttpOpen(L"CHY-keymapper-pc/" APP_VERSION, WINHTTP_ACCESS_TYPE_DEFAULT_PROXY, nullptr, nullptr, 0);
    if (!s) return 0;
    WinHttpSetTimeouts(s, 10000, 10000, 15000, 20000);
    HINTERNET c = WinHttpConnect(s, HOST, INTERNET_DEFAULT_HTTPS_PORT, 0);
    HINTERNET r = c ? WinHttpOpenRequest(c, L"GET", path.c_str(), nullptr, nullptr, nullptr, WINHTTP_FLAG_SECURE | WINHTTP_FLAG_REFRESH) : nullptr;
    std::wstring from = L"bytes " + std::to_wstring(out.size()) + L"-", range = L"Range: bytes=" + std::to_wstring(out.size()) + L"-";
    bool ok = r && WinHttpSendRequest(r, out.empty() ? nullptr : range.c_str(), out.empty() ? 0 : (DWORD)-1, nullptr, 0, 0, 0) && WinHttpReceiveResponse(r, nullptr);
    DWORD code = 0, sz = sizeof code;
    if (ok) WinHttpQueryHeaders(r, WINHTTP_QUERY_STATUS_CODE | WINHTTP_QUERY_FLAG_NUMBER, nullptr, &code, &sz, nullptr);
    if (code == 206 && header(r, WINHTTP_QUERY_CONTENT_RANGE).compare(0, from.size(), from) != 0) { out.clear(); code = 0; }   // 說是續傳，給的卻不是要的那段
    if (code == 416) { out.clear(); code = 0; }
    if (code == 200) out.clear();                    // 不支援續傳，從頭給
    if (code == 200 || code == 206) {
        std::wstring len = header(r, WINHTTP_QUERY_CONTENT_LENGTH);
        long long total = len.empty() ? expect : (long long)out.size() + _wtoi64(len.c_str()), most = expect > 0 ? expect : 4 << 20;
        uint8_t buf[16384];
        for (DWORD n = 0;;) {
            if (!WinHttpReadData(r, buf, sizeof buf, &n)) break;
            if (!n) { full = total <= 0 || (long long)out.size() == total; break; }
            out.insert(out.end(), buf, buf + n);
            if ((long long)out.size() > most) break;
            if (progress) progress((long long)out.size(), total);
        }
    }
    for (HINTERNET x : {r, c, s}) if (x) WinHttpCloseHandle(x);
    return code;
}

// 斷了從斷掉的地方接著下；連續 3 次一點都沒下到才放棄
std::vector<uint8_t> http_get(const std::wstring &path, std::function<void(long long, long long)> progress, long long expect)
{
    std::vector<uint8_t> out;
    for (int fails = 0;;) {
        size_t had = out.size();
        bool full;
        DWORD code = get_once(path, out, progress, expect, full);
        if ((long long)out.size() > (expect > 0 ? expect : 4 << 20)) fail(L"下載的檔案大小不對，請稍後再試");
        if (full && (expect <= 0 || (long long)out.size() == expect)) return out;
        if (full) fail(L"下載的檔案大小不對，請稍後再試");
        if (code >= 400 && code < 500 && code != 408 && code != 429) fail(L"伺服器回應 " + std::to_wstring(code));
        fails = out.size() > had ? 0 : fails + 1;
        if (fails >= 3) fail(code && code != 200 && code != 206 ? L"伺服器回應 " + std::to_wstring(code) : std::wstring(L"連不上伺服器，請檢查網路"));
        Sleep(fails ? 1000u << (fails - 1) : 300);
    }
}

// 格式見 tools/update_sign.py。伺服器被人改了，改出來的清單也過不了這裡
std::vector<uint8_t> open_signed(const std::vector<uint8_t> &d, std::initializer_list<const char *> keys)
{
    const size_t HEAD = 5 + 128;
    std::vector<uint8_t> none;
    if (d.size() <= HEAD || memcmp(d.data(), "KMU1 ", 5) || d[HEAD] != '\n') return none;
    auto hex = [](const char *p, size_t n, uint8_t *out) {
        for (size_t i = 0; i < n; i++) {
            int v = 0;
            for (int k = 0; k < 2; k++) {
                char c = p[2 * i + k];
                int x = c >= '0' && c <= '9' ? c - '0' : c >= 'a' && c <= 'f' ? c - 'a' + 10 : -1;
                if (x < 0) return false;
                v = v * 16 + x;
            }
            out[i] = (uint8_t)v;
        }
        return true;
    };
    uint8_t sig[64], hash[32];
    if (!hex((const char *)d.data() + 5, 64, sig)) return none;
    std::vector<uint8_t> body(d.begin() + HEAD + 1, d.end()), msg = {'K', 'M', 'U', '1', '\n'};
    msg.insert(msg.end(), body.begin(), body.end());
    std::string h = sha256(msg);
    if (h.size() != 64 || !hex(h.c_str(), 32, hash)) return none;
    bool good = false;
    BCRYPT_ALG_HANDLE alg = nullptr;
    if (BCryptOpenAlgorithmProvider(&alg, BCRYPT_ECDSA_P256_ALGORITHM, nullptr, 0) != 0) { trace("這台電腦不支援 ECDSA P-256"); return none; }
    for (const char *k : keys) {
        struct { BCRYPT_ECCKEY_BLOB head; uint8_t xy[64]; } blob = {{BCRYPT_ECDSA_PUBLIC_P256_MAGIC, 32}, {}};
        static_assert(sizeof blob == 72, "公鑰格式");
        BCRYPT_KEY_HANDLE key = nullptr;
        if (!hex(k, 64, blob.xy) || BCryptImportKeyPair(alg, nullptr, BCRYPT_ECCPUBLIC_BLOB, &key, (PUCHAR)&blob, sizeof blob, 0) != 0) continue;
        good |= BCryptVerifySignature(key, nullptr, hash, sizeof hash, sig, sizeof sig, 0) == 0;
        BCryptDestroyKey(key);
    }
    BCryptCloseAlgorithmProvider(alg, 0);
    return good ? body : none;
}

namespace {

struct Parser {
    const char *p, *e;
    void ws() { while (p < e && (*p == ' ' || *p == '\n' || *p == '\r' || *p == '\t')) p++; }
    std::string str() {
        std::string out;
        p++;
        while (p < e && *p != '"') {
            if (*p == '\\' && p + 1 < e) {
                p++;
                char c = *p++;
                if (c == 'n') out += '\n';
                else if (c == 't') out += '\t';
                else if (c == 'u' && p + 4 <= e) {
                    unsigned v = (unsigned)strtoul(std::string(p, 4).c_str(), nullptr, 16);
                    p += 4;
                    if (v < 0x80) out += (char)v;
                    else if (v < 0x800) { out += (char)(0xC0 | v >> 6); out += (char)(0x80 | (v & 63)); }
                    else { out += (char)(0xE0 | v >> 12); out += (char)(0x80 | ((v >> 6) & 63)); out += (char)(0x80 | (v & 63)); }
                } else out += c;
            } else out += *p++;
        }
        p++;
        return out;
    }
    Json val(int depth = 0) {
        Json j;
        ws();
        if (p >= e || depth > 32) return j;
        if (*p == '{') {
            j.t = Json::OBJ;
            p++;
            for (ws(); p < e && *p != '}'; ws()) {
                if (*p == ',') { p++; continue; }
                if (*p != '"') { p = e; break; }
                std::string k = str();
                ws();
                if (p < e && *p == ':') p++;
                j.o[k] = val(depth + 1);
            }
            p++;
        } else if (*p == '[') {
            j.t = Json::ARR;
            p++;
            for (ws(); p < e && *p != ']'; ws()) {
                if (*p == ',') { p++; continue; }
                j.a.push_back(val(depth + 1));
            }
            p++;
        } else if (*p == '"') {
            j.t = Json::STR;
            j.s = str();
        } else if (*p == 't' || *p == 'f' || *p == 'n') {
            j.t = *p == 'n' ? Json::NUL : Json::BOOL;
            j.n = *p == 't';
            while (p < e && isalpha((unsigned char)*p)) p++;
        } else {
            j.t = Json::NUM;
            char *end;
            j.n = strtod(p, &end);
            p = end > p ? end : p + 1;
        }
        return j;
    }
};

} // namespace

Json parse_json(const std::vector<uint8_t> &raw)
{
    Parser p = {(const char *)raw.data(), (const char *)raw.data() + raw.size()};
    return p.val();
}
