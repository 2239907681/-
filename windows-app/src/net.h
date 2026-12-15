// 下載、雜湊、讀 JSON：燒錄（flash.cpp）和程式更新（update.cpp）共用。都連 GitHub Releases，只下載，不上傳任何資料。
#pragma once
#include "app.h"
#include <map>

struct Fail { std::wstring msg; };
[[noreturn]] inline void fail(const std::wstring &m) { throw Fail{m}; }

std::wstring wide(const std::string &s);                    // UTF-8 → UTF-16
std::string md5(const uint8_t *d, size_t n);
std::string sha256(const std::vector<uint8_t> &d);          // 小寫十六進位
std::wstring cache_dir();                                   // %LOCALAPPDATA%\CHY-keymapper
// 會自動重試、續傳，失敗丟 Fail。expect = 應該有多大，0 = 不知道（讀清單，最多 4 MB）
std::vector<uint8_t> http_get(const std::wstring &path, std::function<void(long long, long long)> progress, long long expect);
// 驗更新清單的簽名（ECDSA P-256，公鑰是 X、Y 的十六進位），對就回傳 JSON 原文，不對回傳空的
std::vector<uint8_t> open_signed(const std::vector<uint8_t> &d, std::initializer_list<const char *> keys);

struct Json {
    enum { NUL, NUM, STR, ARR, OBJ, BOOL } t = NUL;
    double n = 0;
    std::string s;
    std::vector<Json> a;
    std::map<std::string, Json> o;
    const Json &operator[](const char *k) const { static Json none; auto it = o.find(k); return it == o.end() ? none : it->second; }
};
Json parse_json(const std::vector<uint8_t> &raw);           // 看不懂就回傳空的
