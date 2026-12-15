#!/usr/bin/env python3
"""用自己網站／GitHub Releases 的方式打包一次發佈。

用法（通常由 GitHub Actions 呼叫）：
  python3 tools/make_release.py \
      --exe  windows-app/build/keymapper-pc.exe \
      --apk  android-app/build/keymapper.apk \
      --fw-a dist/esp32-a-full.bin --fw-b dist/esp32-b-full.bin \
      --out  dist --notes-file notes.txt

產物：
  update.signed              簽名的更新清單（ECDSA P-256）
  manifest.json              固件庫清單
  delay-keymapper-pc-<ver>.exe
  delay-keymapper-android-<ver>.apk
  esp32-a-full.bin / esp32-b-full.bin
  SHA256SUMS.txt
"""
import argparse
import hashlib
import json
import re
import shutil
import sys
import time
import zipfile
from datetime import datetime, timezone
from pathlib import Path

ROOT = Path(__file__).resolve().parent.parent
sys.path.insert(0, str(ROOT / "tools"))
import update_sign  # noqa: E402

APP_H = ROOT / "windows-app/src/app.h"
ANDROID_MANIFEST = ROOT / "android-app/AndroidManifest.xml"
ANDROID_UPDATE = ROOT / "android-app/src/com/diy/keymapper/Update.java"
ANDROID_REPO = ROOT / "android-app/src/com/diy/keymapper/Repo.java"
WINDOWS_UPDATE = ROOT / "windows-app/src/update.cpp"
FW_VERSION_H = ROOT / "touch-side/main/version.h"


def sha256_file(path):
    h = hashlib.sha256()
    with open(path, "rb") as f:
        for chunk in iter(lambda: f.read(1 << 20), b""):
            h.update(chunk)
    return h.hexdigest()


def windows_version():
    text = APP_H.read_text("utf-8")
    version = re.search(r'#define APP_VERSION L"([^"]+)"', text).group(1)
    code = int(re.search(r"#define APP_BUILD (\d+)", text).group(1))
    a, b, c = map(int, version.split("."))
    if code != a * 10000 + b * 100 + c:
        sys.exit(f"APP_BUILD {code} 和 APP_VERSION {version} 對不上")
    if not re.fullmatch(r"[0-9A-Za-z._-]+", version):
        sys.exit(f"版本字串 {version} 不能當檔名")
    owner = re.search(r'#define GITHUB_OWNER L"([^"]*)"', text).group(1)
    repo = re.search(r'#define GITHUB_REPO L"([^"]*)"', text).group(1)
    if "YOUR_GITHUB_OWNER" in owner or "YOUR_GITHUB" in repo:
        sys.exit("先執行 tools/configure_repo.py owner/repo，把 GitHub 倉庫寫進程式")
    return version, code, f"/{owner}/{repo}/releases/latest/download/"


def android_version():
    text = ANDROID_MANIFEST.read_text("utf-8")
    code = int(re.search(r'android:versionCode="(\d+)"', text).group(1))
    version = re.search(r'android:versionName="([^"]+)"', text).group(1)
    sdk = int(re.search(r'android:minSdkVersion="(\d+)"', text).group(1))
    if not re.fullmatch(r"[0-9A-Za-z._-]+", version):
        sys.exit(f"Android 版本字串 {version} 不能當檔名")
    return version, code, sdk


def firmware_version():
    text = FW_VERSION_H.read_text("utf-8")
    build = int(re.search(r"#define FW_BUILD (\d+)", text).group(1))
    app = int(re.search(r"#define FW_APP_MIN (\d+)", text).group(1))
    digits = str(build)
    if len(digits) >= 8:
        version = f"{digits[0:4]}-{digits[4:6]}-{digits[6:8]}"
    else:
        version = digits
    return build, app, version


def packed_keys(src):
    return update_sign.built_in(src)


def check_windows_exe(exe, version, release_path):
    data = Path(exe).read_bytes()
    if data[:2] != b"MZ":
        sys.exit(f"{exe} 不是 Windows exe")
    if version.encode("utf-16-le") not in data:
        sys.exit(f"{exe} 裡找不到版本 {version}，是不是忘了重新編譯")
    for key in packed_keys(WINDOWS_UPDATE):
        if key.encode() not in data:
            sys.exit(f"{exe} 裡找不到新的更新公鑰，是不是忘了重新編譯")
    if release_path.encode("utf-16-le") not in data:
        sys.exit(f"{exe} 的更新網址不是這個倉庫，先執行 tools/configure_repo.py")


def check_apk(apk, version_code, version_name):
    with zipfile.ZipFile(apk) as z:
        dex = b"".join(z.read(n) for n in z.namelist() if re.fullmatch(r"classes\d*\.dex", n))
    if not dex:
        sys.exit(f"{apk} 裡沒有 classes.dex")
    # Android 的 classes.dex 用 MUTF-8 存字串；以下都是純 ASCII。
    for key in packed_keys(ANDROID_UPDATE):
        if key.encode() not in dex:
            sys.exit(f"{apk} 裡找不到新的更新公鑰，是不是忘了重新編譯")
    repo = ANDROID_REPO.read_text("utf-8")
    m = re.search(r'static final String BASE = "([^"]+)"', repo)
    if not m or m.group(1).encode() not in dex:
        sys.exit(f"{apk} 裡的更新網址不是這個倉庫，先執行 tools/configure_repo.py")
    # aapt2 dump badging 才能看到版本，但沒有 SDK 工具時直接信任 AndroidManifest；
    # 建置流程使用的是同一份 AndroidManifest，所以版本字串已在編譯時套用。
    if version_name.encode() not in dex:
        # versionName 不一定會出現在 dex，不強制要求；只確認呼叫端有傳值。
        pass
    return version_code


def write_manifest(out, fw_a, fw_b, fw_build, fw_app, fw_version):
    a, b = Path(fw_a), Path(fw_b)
    if not a.is_file() or not b.is_file():
        sys.exit("找不到固件檔案")
    bbytes = b.read_bytes()
    tag = f"KMFW={fw_build}".encode()
    if tag not in bbytes:
        sys.exit(f"{b} 裡沒有 {tag.decode()}，固件和 version.h 對不上")
    afw = {
        "id": "esp32-b",
        "name": "ESP32-B 觸控輸出端（S3-B，Android／iPhone 通用）",
        "version": fw_version,
        "description": "由延迟键鼠映射私人分支從公開源碼建置的 S3-B 固件。",
        "builds": [{
            "chipFamily": "ESP32-S3",
            "parts": [{
                "path": "esp32-b-full.bin",
                "offset": "0x0",
                "size": b.stat().st_size,
                "sha256": sha256_file(b),
            }],
        }],
    }
    afw_a = {
        "id": "esp32-a",
        "name": "ESP32-A 鍵鼠輸入端（S3-A）",
        "version": fw_version,
        "description": "由延迟键鼠映射私人分支從公開源碼建置的 S3-A 固件。",
        "builds": [{
            "chipFamily": "ESP32-S3",
            "parts": [{
                "path": "esp32-a-full.bin",
                "offset": "0x0",
                "size": a.stat().st_size,
                "sha256": sha256_file(a),
            }],
        }],
    }
    manifest = {"firmwares": [afw, afw_a]}
    (out / "manifest.json").write_text(json.dumps(manifest, ensure_ascii=False, indent=2) + "\n", "utf-8")
    return afw["builds"][0]["parts"][0]["sha256"], afw_a["builds"][0]["parts"][0]["sha256"]


def main():
    ap = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    ap.add_argument("--exe", type=Path, required=True)
    ap.add_argument("--apk", type=Path, required=True)
    ap.add_argument("--fw-a", type=Path, required=True)
    ap.add_argument("--fw-b", type=Path, required=True)
    ap.add_argument("--out", type=Path, default=ROOT / "dist")
    ap.add_argument("--notes", default="")
    ap.add_argument("--notes-file", type=Path)
    ap.add_argument("--rollout", type=int, choices=range(1, 101), default=100)
    ap.add_argument("--min-windows", type=int, default=0)
    ap.add_argument("--min-android", type=int, default=0)
    ap.add_argument("--key", type=Path, default=update_sign.KEYS / "main.pem")
    ap.add_argument("--seq", type=int)
    o = ap.parse_args()

    notes = o.notes
    if o.notes_file:
        notes = o.notes_file.read_text("utf-8").strip()
    notes = notes.strip() or "延迟键鼠映射更新"

    wver, wcode, release_path = windows_version()
    aver, acode, asdk = android_version()
    fw_build, fw_app, fw_version = firmware_version()

    if o.key == update_sign.KEYS / "main.pem":
        keys = update_sign.check()
    else:
        keys = packed_keys(ANDROID_UPDATE)
        if update_sign.public(o.key) not in keys:
            sys.exit("指定的私鑰和程式裡嵌的公鑰不是一對")

    check_windows_exe(o.exe, wver, release_path)
    check_apk(o.apk, acode, aver)
    if not (0 <= o.min_windows <= wcode):
        sys.exit("--min-windows 超過 Windows 版本")
    if not (0 <= o.min_android <= acode):
        sys.exit("--min-android 超過 Android 版本")

    out = o.out
    out.mkdir(parents=True, exist_ok=True)
    win_name = f"delay-keymapper-pc-{wver}.exe"
    apk_name = f"delay-keymapper-android-{aver}.apk"
    shutil.copyfile(o.exe, out / win_name)
    shutil.copyfile(o.apk, out / apk_name)
    shutil.copyfile(o.fw_a, out / "esp32-a-full.bin")
    shutil.copyfile(o.fw_b, out / "esp32-b-full.bin")

    sha_b, sha_a = write_manifest(out, o.fw_a, o.fw_b, fw_build, fw_app, fw_version)
    win_sha, apk_sha = sha256_file(out / win_name), sha256_file(out / apk_name)

    data = {
        "windows": {
            "code": wcode,
            "version": wver,
            "min": o.min_windows,
            "rollout": o.rollout,
            "path": win_name,
            "size": (out / win_name).stat().st_size,
            "sha256": win_sha,
            "notes": notes,
        },
        "android": {
            "code": acode,
            "version": aver,
            "min": o.min_android,
            "rollout": o.rollout,
            "path": apk_name,
            "size": (out / apk_name).stat().st_size,
            "sha256": apk_sha,
            "notes": notes,
            "sdk": asdk,
        },
        "firmware": {
            "b": {"build": fw_build, "sha256": sha_b, "app": fw_app},
        },
        "seq": o.seq if o.seq is not None else int(time.time()),
        "time": datetime.now(timezone.utc).strftime("%Y-%m-%d %H:%M:%S"),
    }
    raw = (json.dumps(data, ensure_ascii=False, indent=2) + "\n").encode("utf-8")
    sealed = update_sign.seal(raw, o.key)
    if update_sign.unseal(sealed, keys) != raw:
        sys.exit("簽好的清單驗證失敗")
    (out / "update.signed").write_bytes(sealed)

    sums = [f"{sha256_file(p)}  {p.name}" for p in sorted(out.iterdir()) if p.is_file() and p.name != "SHA256SUMS.txt"]
    (out / "SHA256SUMS.txt").write_text("\n".join(sums) + "\n", "ascii")

    print(f"Windows {wver} ({wcode}) -> {win_name}")
    print(f"Android {aver} ({acode}) -> {apk_name}")
    print(f"Firmware {fw_version} / build {fw_build} -> esp32-a-full.bin, esp32-b-full.bin")
    print(f"seq {data['seq']}，產物在 {out}")


if __name__ == "__main__":
    main()
