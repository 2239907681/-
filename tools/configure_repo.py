#!/usr/bin/env python3
"""把私人分支的 GitHub 仓库位址寫進 PC 端和 Android 端的更新設定。

用法：
  python3 tools/configure_repo.py owner/repo

CI 會用 ${{ github.repository }} 自動呼叫；本地建置時要先執行一次。
"""
import re
import sys
from pathlib import Path

ROOT = Path(__file__).resolve().parent.parent
APP_H = ROOT / "windows-app/src/app.h"
REPO_JAVA = ROOT / "android-app/src/com/diy/keymapper/Repo.java"


def replace_one(path, pattern, repl):
    text = path.read_text("utf-8")
    new, count = re.subn(pattern, repl, text, flags=re.M)
    if count != 1:
        sys.exit(f"{path.relative_to(ROOT)}：找到 {count} 個符合的位置，預期 1 個")
    path.write_text(new, "utf-8")
    return new


def main():
    if len(sys.argv) != 2:
        sys.exit(__doc__)
    full = sys.argv[1].strip().removesuffix(".git")
    if full.startswith("https://github.com/"):
        full = full[len("https://github.com/"):]
    m = re.fullmatch(r"([A-Za-z0-9_.-]+)/([A-Za-z0-9_.-]+)", full)
    if not m:
        sys.exit("倉庫要寫成 owner/repo，例如 yourname/delay-keymapper")
    owner, repo = m.groups()
    replace_one(APP_H, r'^#define GITHUB_OWNER L"[^"]*"', f'#define GITHUB_OWNER L"{owner}"')
    replace_one(APP_H, r'^#define GITHUB_REPO L"[^"]*"', f'#define GITHUB_REPO L"{repo}"')
    replace_one(
        REPO_JAVA,
        r'static final String BASE = "https://github\.com/[^/"]+/[^/"]+/releases/latest/download/";',
        f'static final String BASE = "https://github.com/{owner}/{repo}/releases/latest/download/";',
    )
    print(f"更新來源：https://github.com/{owner}/{repo}/releases/latest/download/")


if __name__ == "__main__":
    main()
