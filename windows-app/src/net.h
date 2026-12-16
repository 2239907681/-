// 下载、杂凑、读 JSON：烧录（flash.cpp）和程式更新（update.cpp）共用。都连 GitHub Releases，只下载，不上传任何资料。
#pragma once
#include "app.h"
#include <map>

struct Fail { std::wstring msg; };
[[noreturn]] inline void fail(const std::wstring &m) { throw Fail{m}; }

std::wstring wide(const std::string &s);                    // UTF-8 → UTF-16
std::string md5(const uint8_t *d, size_t n);
std::string sha256(const std::vector<uint8_t> &d);          // 小写十六进位
std::wstring cache_dir();                                   // %LOCALAPPDATA%\CHY-keymapper
// 会自动重试、续传，失败丢 Fail。expect = 应该有多大，0 = 不知道（读清单，最多 4 MB）
std::vector<uint8_t> http_get(const std::wstring &path, std::function<void(long long, long long)> progress, long long expect);
// 验更新清单的签名（ECDSA P-256，公钥是 X、Y 的十六进位），对就回传 JSON 原文，不对回传空的
std::vector<uint8_t> open_signed(const std::vector<uint8_t> &d, std::initializer_list<const char *> keys);

struct Json {
    enum { NUL, NUM, STR, ARR, OBJ, BOOL } t = NUL;
    double n = 0;
    std::string s;
    std::vector<Json> a;
    std::map<std::string, Json> o;
    const Json &operator[](const char *k) const { static Json none; auto it = o.find(k); return it == o.end() ? none : it->second; }
};
Json parse_json(const std::vector<uint8_t> &raw);           // 看不懂就回传空的
