#!/bin/bash
# 雙擊啟動本機自動燒錄網頁（http://127.0.0.1:8790/）。關掉這個終端機視窗就停止。
cd "$(dirname "$0")"
PY="$(cd ../.. && pwd)/.tools/espressif/python_env/idf5.5_py3.9_env/bin/python"
[ -x "$PY" ] || { echo "找不到 ESP-IDF 的 Python：$PY"; read -r; exit 1; }
exec "$PY" autoflash.py
