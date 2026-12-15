#!/bin/bash
# 專案內的 ESP-IDF（全部在 .tools/，不影響系統）。用法：./idf.sh <專案目錄> build
ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
export IDF_PATH="$ROOT/.tools/esp-idf-v5.5.1"
export IDF_TOOLS_PATH="$ROOT/.tools/espressif"
export IDF_GITHUB_ASSETS="dl.espressif.cn/github_assets"
export PIP_INDEX_URL="https://mirrors.aliyun.com/pypi/simple"
export IDF_COMPONENT_STORAGE_URL="https://components-file.espressif.cn"
export PYTHONWARNINGS=ignore
PROJECT="$1"; shift
. "$IDF_PATH/export.sh" >/dev/null || exit 1
exec idf.py -C "$ROOT/$PROJECT" "$@"
