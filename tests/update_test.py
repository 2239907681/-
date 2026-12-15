#!/usr/bin/env python3
"""強制更新的加固：驗簽、續傳重試（Signed.java、Fetch.java）和發佈工具。用臨時金鑰和本機伺服器，不碰正式的檔案。
用法：python3 tests/update_test.py <編譯好的 class 目錄>（tests/run.sh 會叫）"""
import hashlib, http.server, json, os, subprocess, sys, tempfile, threading
from pathlib import Path

ROOT = Path(__file__).resolve().parent.parent
sys.path.insert(0, str(ROOT / "tools"))
sys.dont_write_bytecode = True
import app_release, update_sign

T = Path(tempfile.mkdtemp())
JAVA = [str(ROOT / ".tools/android/jdk/Contents/Home/bin/java"), "-cp", sys.argv[1], "com.diy.keymapper.UpdateCheck"]
ENV = {k: v for k, v in os.environ.items() if "proxy" not in k.lower()}


def java(*a):
    return subprocess.run([*JAVA, *map(str, a)], check=True, capture_output=True, text=True, env=ENV).stdout


# ---------------------------------------------------------------- 驗簽
for n in ("main", "backup", "thief"):
    update_sign.new_key(T / f"{n}.pem")
pub = {n: update_sign.public(T / f"{n}.pem") for n in ("main", "backup", "thief")}
keys = [pub["main"], pub["backup"]]
raw = '{"seq": 3, "android": {"notes": "繁體中文"}}\n'.encode()


def opened(d):
    (T / "s").write_bytes(d)
    j = java("open", T / "s", *keys)
    try:
        p = update_sign.unseal(d, keys) == raw
    except ValueError:
        p = False
    assert j.startswith("OK") == p, (j, p)                   # Java 和 Python 的判斷要一樣
    return j == "OK 64 " + raw.decode()


for _ in range(12):                                           # r、s 的長度每次不同，多試幾次
    assert opened(update_sign.seal(raw, T / "main.pem"))
good = update_sign.seal(raw, T / "main.pem")
assert opened(update_sign.seal(raw, T / "backup.pem"))
assert not opened(update_sign.seal(raw, T / "thief.pem"))
assert not opened(good.replace(b'"seq": 3', b'"seq": 9'))
assert not opened(good + b" ")
assert not opened(raw)
assert not opened(good[:100])
assert not opened(b"KMU1 " + b"0" * 128 + b"\n" + raw)
assert not opened(b"KMU1 " + b"f" * 128 + b"\n" + raw)
assert not opened(b"KMU1 " + b"zz" * 64 + b"\n" + raw)

# ---------------------------------------------------------------- 續傳
FILE = os.urandom(200_000)
mode, asked = {}, []


class H(http.server.BaseHTTPRequestHandler):
    def do_GET(self):
        m, r = self.path[1:], self.headers.get("Range")
        asked.append(r)
        n = mode[m] = mode.get(m, 0) + 1
        at = int(r[6:-1]) if r and m != "norange" else 0
        if m == "gone" or m == "down" or m == "flaky" and n < 3:
            return self.send_error(404 if m == "gone" else 503)
        if m == "wrong" and r:
            at = 0                                             # 說是續傳卻從頭給
        self.send_response(206 if r and m != "norange" else 200)
        if r and m != "norange":
            self.send_header("Content-Range", f"bytes {at}-{len(FILE) - 1}/{len(FILE)}")
        body = FILE[at:]
        if m == "huge":
            body += b"x" * 500_000
        self.send_header("Content-Length", str(len(body)))
        self.end_headers()
        if m in ("cut", "norange") and n < 4:
            body = body[:60_000]                               # 傳一半就斷線
        try:
            self.wfile.write(body)
        except OSError:
            pass

    def log_message(self, *a):
        pass


srv = http.server.ThreadingHTTPServer(("127.0.0.1", 0), H)
threading.Thread(target=srv.serve_forever, daemon=True).start()
url = f"http://127.0.0.1:{srv.server_port}/"
ok = "OK " + hashlib.sha256(FILE).hexdigest()


def fetch(m, before=None):
    part = T / f"{m}.part"
    if before is not None:
        part.write_bytes(before)
    asked.clear()
    return java("fetch", url + m, part, len(FILE)), part


assert fetch("plain")[0] == ok and asked == [None]
assert fetch("cut")[0] == ok and len(asked) == 4 and asked[-1] == "bytes=180000-", asked
assert fetch("half", FILE[:150_000])[0] == ok and asked == ["bytes=150000-"]     # 上次關掉 APP 留下的一半
assert fetch("full", FILE)[0] == ok and asked == []                               # 早就下載完了
assert fetch("long", FILE + b"x")[0] == ok and asked == [None]
assert fetch("wrong", FILE[:100])[0] == ok
assert fetch("flaky")[0] == ok and len(asked) == 3
assert fetch("norange")[0] == ok and len(asked) == 4
r, part = fetch("huge")
assert r.startswith("NO") and not part.exists()
assert fetch("gone")[0].startswith("NO") and len(asked) == 1                       # 404 不用一直重試
assert fetch("down")[0].startswith("NO") and len(asked) == 4
srv.shutdown()

# ---------------------------------------------------------------- 發佈工具
lib, out = T / "lib", T / "app"
lib.mkdir()
app_release.LIB = lib


def put_fw(build):
    f = b"x" * 100 + b"KMFW=%d" % build
    (lib / "b.bin").write_bytes(f)
    part = {"path": "b.bin", "offset": "0x0", "sha256": hashlib.sha256(f).hexdigest()}
    (lib / "manifest.json").write_text(json.dumps({"firmwares": [{"id": "esp32-b", "builds": [{"parts": [part]}]}]}))


pkg = {"code": 48, "version": "2.9.7", "path": "android/a-48.apk", "sdk": 26}
app_release.android = lambda p: dict(pkg)
real_need = app_release.need
app_release.need = lambda f, n: 0
(T / "x.apk").write_bytes(b"apk one")


def release(*a):
    sys.argv = ["app_release.py", "--out", str(out), "--key", str(T / "main.pem"), *map(str, a)]
    sys.stdout = open(os.devnull, "w")
    try:
        app_release.main()
        return None
    except SystemExit as e:
        return str(e.code)
    finally:
        sys.stdout.close()
        sys.stdout = sys.__stdout__


def lists():
    return json.loads(update_sign.unseal((out / "update.signed").read_bytes(), keys)), json.loads((out / "update.json").read_text())


out.mkdir()
(out / "android").mkdir()
(out / "android/old.apk").write_bytes(b"old")
(out / "update.json").write_text(json.dumps({"android": {"code": 42, "version": "2.9.1", "min": 42, "path": "android/old.apk", "size": 3, "sha256": hashlib.sha256(b"old").hexdigest(), "notes": ""}}))
app = int(__import__("re").search(r"#define FW_APP_MIN (\d+)", (ROOT / "touch-side/main/version.h").read_text()).group(1))
now = int(__import__("re").search(r"#define FW_BUILD (\d+)", (ROOT / "touch-side/main/version.h").read_text()).group(1))
(lib / "manifest.json").write_text('{"firmwares": []}')
QUARK = "https://pan.quark.cn/s/abc123?pwd=Ab1c"
new = ("--android", T / "x.apk", "--notes", "n")
assert "夸克" in release(*new)                                                      # 沒有夸克鏈接不給發
assert "夸克" in release(*new, "--quark", "https://example.com/s/1")
assert not (out / "update.signed").exists()
assert release(*new, "--quark", QUARK, "--rollout", 10) is None
s, p = lists()
assert s["quarkCode"] == "Ab1c" and "quarkWin" not in s
assert s["seq"] == 1 and s["quark"] == QUARK and s["android"]["rollout"] == 10 and s["android"]["min"] == 42 and s["android"]["sdk"] == 26
assert p["android"]["code"] == 42                                                   # 舊版看不懂放量：先不給
assert release("--force", "android") is None
s, p = lists()
assert s["seq"] == 2 and s["quark"] == QUARK and s["android"]["min"] == 48 == p["android"]["min"] and s["android"]["rollout"] == 100
(T / "x.apk").write_bytes(b"apk two")
assert "加版本號" in release(*new)
assert "Windows 版的夸克" in release("--windows", T / "x.apk", "--notes", "n")           # 兩端各用自己的資料夾
assert release("--relax", "both") is None
s, p = lists()
assert s["seq"] == 3 and s["android"]["min"] == 0 == p["android"]["min"]
if app:
    put_fw(now)
    assert "才認得" in release()                                                   # 固件要新 APP，但還有人沒被帶到新 APP
    pkg["code"] = app - 1
    assert release("--relax", "android") is None                                    # 救急不能被擋
    assert release("--force", "android") is None
    assert lists()[0]["firmware"]["b"] == {"build": now, "sha256": json.loads((lib / "manifest.json").read_text())["firmwares"][0]["builds"][0]["parts"][0]["sha256"], "app": app}
(out / "android/a-48.apk").write_bytes(b"broken!")
assert "清單不符" in release()
update_sign.check()
print("update checks ok")
