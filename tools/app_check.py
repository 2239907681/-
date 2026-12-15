#!/usr/bin/env python3
"""上線後的核對：像用戶的手機、電腦一樣，從網站下載更新清單、驗簽名，再把安裝檔下載下來核對。deploy.sh 最後會自動執行。
用法：python3 tools/app_check.py [網址]"""
import hashlib, json, sys, time, urllib.request
from pathlib import Path
import update_sign

BASE = sys.argv[1] if len(sys.argv) > 1 else "https://chenhaoyue.top/flasher/"
LOCAL = Path("/Users/chy/MeWeb/flasher")


def get(path):
    for i in range(3):
        try:
            with urllib.request.urlopen(urllib.request.Request(BASE + path, headers={"User-Agent": "CHY-keymapper", "Cache-Control": "no-cache"}), timeout=20) as r:
                return r.read()
        except OSError as e:
            if i == 2:
                sys.exit(f"不對：{path} 下載不了（{e}）")
            time.sleep(2)


def check(what, d, path):
    raw = get("app/" + path)
    if len(raw) != d["size"] or hashlib.sha256(raw).hexdigest() != d["sha256"]:
        sys.exit(f"不對：線上的 {path} 和清單不符")
    print(f"  {what} {d['version']} 正確（{len(raw)} byte）")


def main():
    plain = get("app/update.json")
    if plain != (LOCAL / "app/update.json").read_bytes():
        sys.exit("不對：線上的 update.json 和本機不同")
    print("舊版用的清單：")
    for k, d in json.loads(plain).items():
        if k != "firmware":
            check(k, d, d["path"])
    if not (LOCAL / "app/update.signed").exists():
        return print("還沒有簽過名的清單")
    sealed = get("app/update.signed")
    try:
        data = json.loads(update_sign.unseal(sealed, update_sign.built_in(update_sign.SOURCES[0])))
    except ValueError as e:
        sys.exit(f"不對：{e}")
    if sealed != (LOCAL / "app/update.signed").read_bytes():
        sys.exit("不對：線上的 update.signed 和本機不同")
    print(f"簽過名的清單（第 {data['seq']} 份）：")
    for k in ("android", "windows"):
        if k in data:
            check(k, data[k], data[k]["path"])
    live = {p["sha256"].lower() for f in json.loads(get("firmware/manifest.json"))["firmwares"] for b in f["builds"] for p in b["parts"] if p.get("sha256")}
    for k, d in data.get("firmware", {}).items():
        if d["sha256"] not in live:
            sys.exit(f"不對：固件庫裡沒有清單說的 {k} 固件 {d['build']}")
    print("更新清單核對完成")


if __name__ == "__main__":
    main()
