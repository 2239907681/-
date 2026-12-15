#!/usr/bin/env python3
"""發佈 APP／Windows 版的更新：檔案放進網站的 flasher/app/，並寫好簽過名的更新清單。只改本機檔案，不部署。

  第一步，提醒更新（可以先推給一部分人）：
    python3 tools/app_release.py --android <apk> --windows <exe> --notes "改了什麼" [--rollout 10]
  第二步，確認沒問題後改成一定要更新：
    python3 tools/app_release.py --force android|windows|both
  出事了，馬上解除強制：
    python3 tools/app_release.py --relax android|windows|both
  放量：--rollout N 單獨用 = 把目前這版改成推給百分之 N
  夸克網盤資料夾：--quark（APP 的）、--quark-windows（Windows 版的）https://pan.quark.cn/s/…?pwd=提取碼，設一次就一直沿用；沒設過不能發佈那一端的新版
  只換了板子固件：不帶參數執行一次
  --out 換輸出資料夾（試跑用）

每次都要先請用戶把新檔案放進夸克資料夾。之後到 /Users/chy/MeWeb/flasher 執行 ./deploy.sh 才會上線（會先傳安裝檔、後傳清單，再自動核對）。

寫兩份清單：
  update.signed  APP 2.9.7、Windows 1.3.1 以後用的，簽名見 tools/update_sign.py
  update.json    更舊的版本用的，沒有簽名，也看不懂 rollout：所以還沒推給所有人時，這份維持原樣
"""
import argparse, hashlib, json, os, re, shutil, subprocess, sys, time
from pathlib import Path
import update_sign

ROOT = Path(__file__).resolve().parent.parent
P4 = ROOT.parent / "ESP32-p4"
LIB = Path("/Users/chy/MeWeb/flasher/firmware")
OUT = Path("/Users/chy/MeWeb/flasher/app")
SAVED = Path("/Users/chy/MeWeb/backup/app-update")
BT = ROOT / ".tools/android/bt"
ENV = {**os.environ, "JAVA_HOME": str(ROOT / ".tools/android/jdk/Contents/Home")}
JAVA, APPH = ROOT / "android-app/src/com/diy/keymapper/Update.java", ROOT / "windows-app/src/app.h"
NAMES = {"android": "APP", "windows": "Windows 版"}


def tool(name):
    return str(next(p for p in BT.rglob(name) if p.is_file()))


def run(*a):
    return subprocess.run(a, check=True, capture_output=True, text=True, env=ENV).stdout


def need(file, name):
    return int(re.search(name + r"\s*=?\s*(\d+)", file.read_text("utf-8")).group(1))


def android(apk):
    dump = run(tool("aapt2"), "dump", "badging", str(apk))
    pkg, code, ver = re.search(r"name='([^']+)' versionCode='(\d+)' versionName='([^']+)'", dump).groups()
    if pkg != "com.diy.keymapper":
        sys.exit(f"套件名稱不對：{pkg}")
    # 簽名金鑰換了手機會拒絕覆蓋安裝，強制更新就會把所有人卡死
    got = re.search(r"SHA-256 digest: (\w+)", run(tool("apksigner"), "verify", "--print-certs", str(apk))).group(1)
    keytool = ENV["JAVA_HOME"] + "/bin/keytool"
    cert = run(keytool, "-J-Duser.language=en", "-list", "-v", "-keystore", str(ROOT / ".tools/android/debug.keystore"), "-storepass", "android")
    if got != re.search(r"SHA256: ([0-9A-F:]+)", cert).group(1).replace(":", "").lower():
        sys.exit("APK 的簽名金鑰和 .tools/android/debug.keystore 不同，已中止")
    # 試看版（連局域網）或金鑰不對的 APK 發出去，用戶就再也收不到更新
    dex = subprocess.run(["unzip", "-p", str(apk), "classes*.dex"], check=True, capture_output=True).stdout
    for s in ["https://chenhaoyue.top/flasher/app/", *update_sign.built_in(JAVA)]:
        if s.encode() not in dex:
            sys.exit(f"APK 裡的更新位址或公鑰不對（找不到 {s[:40]}…），是不是拿成試看版了？")
    return {"code": int(code), "version": ver, "path": f"android/CHY-keymapper-{ver}.apk", "sdk": int(re.search(r"sdkVersion:'(\d+)'", dump).group(1))}


def windows(exe):
    h = APPH.read_text("utf-8")
    ver = re.search(r'#define APP_VERSION L"([\d.]+)"', h).group(1)
    code = int(re.search(r"#define APP_BUILD (\d+)", h).group(1))
    a, b, c = map(int, ver.split("."))
    if code != a * 10000 + b * 100 + c:
        sys.exit(f"app.h 的 APP_BUILD {code} 和 APP_VERSION {ver} 對不上")
    d = exe.read_bytes()
    if d[:2] != b"MZ" or ver.encode("utf-16-le") not in d:
        sys.exit(f"exe 裡沒有版本 {ver}，是不是忘了重新編譯？")
    for k in update_sign.built_in(ROOT / "windows-app/src/update.cpp"):
        if k.encode() not in d:
            sys.exit("exe 裡的公鑰不對，是不是忘了重新編譯？")
    return {"code": code, "version": ver, "path": f"windows/CHY-keymapper-pc-{ver}.exe"}


def firmware(old):
    """固件庫裡 S3-B、P4 固件的版本，從檔案裡的 KMFW= 字串讀（touch-side/main/version.h）"""
    out = {}
    for f in json.loads((LIB / "manifest.json").read_text("utf-8"))["firmwares"]:
        key = {"esp32-b": "b", "esp32-p4": "p4"}.get(f["id"])
        if not key:
            continue
        part = max(f["builds"][0]["parts"], key=lambda p: int(p["offset"], 0))
        raw = (LIB / part["path"]).read_bytes()
        sha = hashlib.sha256(raw).hexdigest()
        if sha != part["sha256"].lower():
            sys.exit(f"固件庫的 {part['path']} 和 manifest.json 的 SHA-256 不符")
        tags = set(re.findall(rb"KMFW=(\d{10})", raw))
        if len(tags) > 1:
            sys.exit(f"{part['path']} 裡有多個版本號")
        if not tags:
            continue                                      # 2026-12-14 第 1 版以前沒有版本號
        build, was = int(tags.pop()), old.get(key, {})
        if build < was.get("build", 0) or build == was.get("build") and sha != was["sha256"]:
            sys.exit(f"{key} 固件 {build} 沒有比線上的新，請先加大 version.h 的 FW_BUILD 再編譯")
        h = ((P4 if key == "p4" else ROOT) / "touch-side/main/version.h").read_text("utf-8")
        if int(re.search(r"#define FW_BUILD (\d+)", h).group(1)) == build:
            app = int(re.search(r"#define FW_APP_MIN (\d+)", h).group(1))
        elif was.get("build") == build:
            app = was.get("app", 0)
        else:
            sys.exit(f"固件庫的 {key} 固件是 {build}，和源碼 version.h 的版本不同，不知道它需要哪一版 APP")
        out[key] = {"build": build, "sha256": sha, "app": app}
    return out


def which(v):
    return ("android", "windows") if v == "both" else (v,) if v else ()


def main():
    ap = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    ap.add_argument("--android", type=Path)
    ap.add_argument("--windows", type=Path)
    ap.add_argument("--notes", default="")
    ap.add_argument("--rollout", type=int, choices=range(1, 101), metavar="1..100")
    ap.add_argument("--force", choices=("android", "windows", "both"))
    ap.add_argument("--relax", choices=("android", "windows", "both"))
    ap.add_argument("--quark")
    ap.add_argument("--quark-windows")
    ap.add_argument("--out", type=Path, default=OUT)
    ap.add_argument("--key", type=Path, default=update_sign.KEYS / "main.pem", help="主金鑰丟了就用 backup.pem")
    o = ap.parse_args()
    new = {k: p for k, p in (("android", o.android), ("windows", o.windows)) if p}
    if new and not o.notes:
        ap.error("要給 --notes")
    if set(which(o.force)) & set(which(o.relax)):
        ap.error("--force 和 --relax 不能同時用在同一個")
    if o.rollout and o.rollout < 100 and o.force:
        ap.error("一定要更新時不能只推給一部分人")

    keys = update_sign.check() if o.key.parent == update_sign.KEYS else [update_sign.public(o.key)]   # 後者只有測試用
    signed, plain = o.out / "update.signed", o.out / "update.json"
    data = json.loads(update_sign.unseal(signed.read_bytes(), keys)) if signed.exists() else json.loads(plain.read_text("utf-8")) if plain.exists() else {}
    old_plain = json.loads(plain.read_text("utf-8")) if plain.exists() else {}

    for link, name in ((o.quark, "quark"), (o.quark_windows, "quarkWin")):     # APP 2.9.7 讀 quark，Windows 1.3.2 起讀 quarkWin
        if not link:
            continue
        m = re.fullmatch(r"https://pan\.quark\.cn/s/[0-9A-Za-z]+(?:\?pwd=(\w+))?", link)
        if not m:
            sys.exit("夸克鏈接要是 https://pan.quark.cn/s/… 的分享鏈接")
        data[name], data[name + "Code"] = link, m[1] or ""
    for key, name in (("android", "quark"), ("windows", "quarkWin")):
        if key in new and not data.get(name):
            sys.exit(f"還沒有{NAMES[key]}的夸克網盤資料夾鏈接，請先向用戶要，用 --{'quark' if key == 'android' else 'quark-windows'} 設定（設一次就好）")

    data["firmware"] = lib = firmware(data.get("firmware", {}))
    for key, src in new.items():
        for board, n in ((("b", need(JAVA, "NEED_B")), ("p4", need(JAVA, "NEED_P4"))) if key == "android" else (("b", need(APPH, "NEED_FW")),)):
            if lib.get(board, {}).get("build", 0) < n:
                sys.exit(f"{NAMES[key]} 需要 {board} 固件 {n}，固件庫裡是 {lib.get(board, {}).get('build', '沒有版本號的舊版')}：先更新固件庫（可以和 APP 一起部署）")
        info = (android if key == "android" else windows)(src)
        old, raw = data.get(key, {}), src.read_bytes()
        sha = hashlib.sha256(raw).hexdigest()
        if info["code"] < old.get("code", 0) or info["code"] == old.get("code") and sha != old["sha256"]:
            sys.exit(f"{key} {info['version']} 沒有比線上的 {old['version']} 新，請先加版本號")
        (o.out / info["path"]).parent.mkdir(parents=True, exist_ok=True)
        shutil.copyfile(src, o.out / info["path"])
        data[key] = {**info, "min": old.get("min", 0), "rollout": 100, "size": len(raw), "sha256": sha, "notes": o.notes}

    for key in ("android", "windows"):
        d = data.get(key)
        if not d:
            continue
        if o.rollout and (key in new or not new):
            d["rollout"] = o.rollout
        if key in which(o.force):
            d["min"], d["rollout"] = d["code"], 100
        if key in which(o.relax):
            d["min"] = 0
        d.setdefault("rollout", 100)
        raw = (o.out / d["path"]).read_bytes()
        if len(raw) != d["size"] or hashlib.sha256(raw).hexdigest() != d["sha256"]:
            sys.exit(f"{d['path']} 和清單不符，已中止")
        if not 0 <= d["min"] <= d["code"]:
            sys.exit(f"{key} 的最低版本 {d['min']} 比最新版 {d['code']} 還新，會把所有人鎖住")

    # 新固件要新 APP 才認得時，所有人都要先被帶到那一版，不然燒完就連不上
    for board, f in lib.items():
        low = data.get("android", {}).get("min", 0)
        if f["app"] > low and o.relax:                       # 解除強制是救急，不能擋
            print(f"注意：{board} 固件要 APP versionCode {f['app']} 以上才認得，解除強制後，還沒更新的人不要燒新固件")
        elif f["app"] > low:
            sys.exit(f"固件庫的 {board} 固件 {f['build']} 要 APP versionCode {f['app']} 以上才認得，但線上還允許 {low or '任何版本'}。"
                     "請把 APP 一起設成一定要更新（--force android），或先不要換固件庫")

    data["seq"], data["time"] = data.get("seq", 0) + 1, time.strftime("%Y-%m-%d %H:%M:%S")
    sealed = update_sign.seal((json.dumps(data, ensure_ascii=False, indent=2) + "\n").encode(), o.key)
    update_sign.unseal(sealed, keys)                        # 用程式裡的公鑰再驗一次
    if o.out == OUT and plain.exists():                      # 留著上一份，出事可以對照
        keep = SAVED / time.strftime("%Y%m%d-%H%M%S")
        keep.mkdir(parents=True)
        for f in (signed, plain):
            if f.exists():
                shutil.copy2(f, keep / f.name)
    signed.write_bytes(sealed)
    legacy = {"firmware": {k: {"build": v["build"], "sha256": v["sha256"]} for k, v in lib.items()}}
    for key in ("android", "windows"):
        d = data.get(key)
        if d and d["rollout"] == 100:
            legacy[key] = {k: d[k] for k in ("code", "version", "min", "path", "size", "sha256", "notes")}
        elif key in old_plain:
            legacy[key] = {**old_plain[key], "min": min(old_plain[key]["min"], d["min"] if d else 0)}
    plain.write_text(json.dumps(legacy, ensure_ascii=False, indent=2) + "\n", "utf-8")

    print(f"第 {data['seq']} 份清單")
    for key, name in (("android", "quark"), ("windows", "quarkWin")):
        print(f"{NAMES[key]}的夸克：{data.get(name) or '還沒有'}")
    for key in ("android", "windows"):
        if key in data:
            d = data[key]
            print(f"{NAMES[key]} {d['version']}：" + ("一定要更新" if d["min"] == d["code"] else f"提醒更新，推給 {d['rollout']}%" + (f"；{d['min']} 以下一定要更新" if d["min"] else "")))
    for k, v in lib.items():
        print(f"固件 {k}：{v['build']}")
    if new:
        print("部署前先確認：新檔案已經放進夸克資料夾")


if __name__ == "__main__":
    main()
